import { computed, ref, onBeforeUnmount } from 'vue'
import { api, ApiError } from '../sales'
import { key, shift, type Library, type Query, type Result, type Release } from '../metrics'
import type { Asset, Directory, Field } from '../data'

export type Chart = 'BAR' | 'LINE' | 'TABLE'
export interface Step {
  query: Query
  chart: Chart
}
export interface Book {
  title: string
  steps: Step[]
  changed: string
}
interface Shelf {
  items: Asset<Book>[]
  edit: boolean
}
type Labels = (string | null)[]
export interface Analysis {
  result: Result
  drivers: { labels: Labels; change: number; contribution: number | null; singlePeriod: boolean }[]
  factors: { metric: string; value: number; prior: number; effect: number }[]
  reason: string | null
  reconciled: number | null
}

export const amount = (v: number | null, unit: string) => {
  if (v == null) return '—'
  const scaled = unit === '分' && Math.abs(v) >= 1000000
  return (
    (scaled ? v / 1000000 : v).toLocaleString('zh-CN', { maximumFractionDigits: 6 }) +
    ' ' +
    (scaled ? '万元' : unit)
  )
}
export const signed = (n: number | null, u: string) => (n != null && n > 0 ? '+' : '') + amount(n, u)
export const label = (labels: Labels) => labels.map((s) => s ?? '空值').join(' / ')
export const period = (q: Query) => (q.start && q.end ? q.start + ' 至 ' + shift(q.end, -1) : '全部可用日期')

export function useStudy(initial?: Query) {
  const library = ref<Library>()
  const data = ref<Directory>()
  const shelf = ref<Shelf>()
  const book = ref<Asset<Book>>()
  const steps = ref<Step[]>([])
  const cursor = ref(-1)
  const report = ref<Analysis>()
  const busy = ref(false)
  const warning = ref('')
  const notice = ref('')
  const title = ref('')
  const chart = ref<Chart>('BAR')
  let live = true
  onBeforeUnmount(() => {
    live = false
  })
  const result = computed(() => report.value?.result)
  const dataset = (metric: Release) =>
    data.value?.datasets.find(
      (item) => item.id === metric.spec.dataset && item.body.version === metric.spec.version,
    )?.body.published
  const metrics = computed(() => library.value?.current.filter((m) => dataset(m)) ?? [])
  const metric = (k: string) => metrics.value.find((m) => key(m) === k)
  const dimensions = (release: Release) =>
    dataset(release)?.fields.filter((f) => ['DIMENSION', 'TIME'].includes(f.role)) ?? []
  const fields = computed(() => (result.value ? dimensions(result.value.metric) : []))
  const field = (k: string) => fields.value.find((f) => f.key === k)?.name ?? k
  const dirty = ref(false)
  const problem = (err: unknown) => {
    if (err instanceof ApiError && [401, 403].includes(err.status)) {
      report.value = book.value = shelf.value = data.value = library.value = undefined
      title.value = ''
      steps.value = []
      cursor.value = -1
    }
    warning.value =
      err instanceof ApiError && err.status === 409
        ? '条件已过期或范围超过当前批次。请重新选择时间或重新加载分析。'
        : err instanceof ApiError && err.status === 400
          ? '分组、日期或筛选值无效，请核对指标口径和数据范围。'
          : err instanceof Error
            ? err.message
            : '服务暂时不可用，请稍后重试。'
  }
  async function attempt(fn: () => Promise<void>) {
    if (busy.value) return
    busy.value = true
    warning.value = notice.value = ''
    try {
      await fn()
    } catch (e) {
      if (live) problem(e)
    } finally {
      busy.value = false
    }
  }
  function defaultQuery(m: Release): Query {
    const dims = dimensions(m)
    const group = dims.find((f) => f.key === 'region') ?? dims.find((f) => f.role === 'DIMENSION') ?? dims[0]
    const time = dims.find((f) => f.role === 'TIME')?.key ?? null
    const end = time ? library.value!.end : null
    return {
      metric: key(m),
      groups: group ? [group.key] : [],
      filters: {},
      time,
      end,
      start: end ? shift(end, -7) : null,
      compare: end ? 'PREVIOUS' : 'NONE',
    }
  }
  function apply(analysis: Analysis, kind: Chart) {
    report.value = analysis
    chart.value = kind
  }
  async function calculate(q: Query) {
    const reply = await api<Analysis>('studies/run', q)
    if (!live) throw new Error('已离开分析页')
    return reply
  }
  function run(q: Query, kind: Chart = chart.value) {
    return attempt(async () => {
      const response = await calculate(q)
      const next = { query: response.result.query, chart: kind }
      const path = steps.value.slice(0, cursor.value + 1)
      if (JSON.stringify(path.at(-1)?.query) !== JSON.stringify(next.query)) {
        if (path.length >= 8) throw new Error('单条路径最多保留 8 步。请保存后新建分析，或回到此前步骤。')
        path.push(next)
        steps.value = path
        cursor.value = path.length - 1
        dirty.value = true
      }
      apply(response, kind)
    })
  }
  function jump(index: number, asset?: Asset<Book>) {
    if (asset && dirty.value && !confirm('放弃当前未保存的分析路径并打开所选记录？')) return
    return attempt(async () => {
      const step = (asset?.body.steps ?? steps.value)[index]
      const response = await calculate(step.query)
      if (asset) {
        steps.value = asset.body.steps
        book.value = asset
        title.value = asset.body.title
        dirty.value = false
      }
      cursor.value = index
      apply(response, step.chart)
    })
  }
  function switchChart(kind: Chart) {
    chart.value = kind
    if (steps.value[cursor.value]) {
      steps.value[cursor.value].chart = kind
      dirty.value = true
    }
  }
  function focus(labels: Labels, next: Field) {
    const q = result.value!.query
    if (labels.some((v) => v == null || v === '')) {
      warning.value = '空值分组无法继续下钻。'
      return
    }
    const filters = { ...q.filters }
    q.groups.forEach((k, i) => (filters[k] = labels[i]!))
    return run({ ...q, groups: [next.key], filters }, next.role === 'TIME' ? 'LINE' : 'BAR')
  }
  function persist(copy = false, remove = false) {
    if (remove && !confirm('删除这条个人分析路径？')) return
    return attempt(async () => {
      const saved = await api<Asset<Book>>('studies/save', {
        id: copy ? null : book.value?.id,
        revision: copy ? 0 : (book.value?.revision ?? 0),
        title: title.value.trim(),
        steps: steps.value,
        remove,
      })
      book.value = remove ? undefined : saved
      dirty.value = remove
      shelf.value = await api<Shelf>('studies')
      notice.value = remove ? '已删除。当前步骤仍可另存。' : '已保存路径，重新打开时将按最新权限计算。'
    })
  }
  function start(m: Release) {
    if (dirty.value && !confirm('新建分析将清除未保存的步骤，继续吗？')) return
    return attempt(async () => {
      const answer = await calculate(defaultQuery(m))
      book.value = undefined
      title.value = m.spec.name + '分析'
      steps.value = [{ query: answer.result.query, chart: 'BAR' }]
      cursor.value = 0
      dirty.value = false
      apply(answer, 'BAR')
    })
  }
  function init() {
    return attempt(async () => {
      const [lib, d, list] = await Promise.all([
        api<Library>('metrics'),
        api<Directory>('data'),
        api<Shelf>('studies'),
      ])
      if (!live) return
      library.value = lib
      data.value = d
      shelf.value = list
      const m = initial ? metric(initial.metric) : (metric('NET@2') ?? metrics.value[0])
      if (!m) throw new Error('暂无匹配的已发布指标，请检查数据集授权及指标版本。')
      const answer = await calculate(initial ?? defaultQuery(m))
      steps.value = [{ query: answer.result.query, chart: 'BAR' }]
      cursor.value = 0
      title.value = m.spec.name + '分析'
      apply(answer, 'BAR')
    })
  }
  init()
  return {
    library,
    shelf,
    book,
    steps,
    cursor,
    report,
    result,
    busy,
    warning,
    notice,
    title,
    chart,
    dirty,
    metrics,
    metric,
    fields,
    field,
    dataset,
    defaultQuery,
    run,
    jump,
    switchChart,
    focus,
    persist,
    start,
    init,
  }
}
