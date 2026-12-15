import { computed, ref, onBeforeUnmount } from 'vue'
import { api, ApiError, submissionId, type Catalog } from '../sales'
import { executable, key, shift, type Library, type Query, type Result, type Release } from '../metrics'
import type { Asset, Directory, Field } from '../data'

export type Chart = 'BAR' | 'LINE' | 'TABLE'
export interface Step {
  query: Query
  chart: Chart
  parent?: number | null
  batch?: string | null
  runId?: string
}
export interface RunNode {
  id: string
  task: string
  parent?: string
  query: Query
  batch: string | null
  chart: Chart
  rating?: string
  state: string
  changed: string
}
export const states: Record<string, string> = {
  AVAILABLE: '批次已就绪',
  READY: '已完成',
  EMPTY: '无记录',
  WAITING: '待数据',
  CHANGED: '批次变化',
  CLARIFY: '待澄清',
  FAILED: '执行失败',
  INTERRUPTED: '已中断',
  RUNNING: '执行中',
  CANCELLED: '已取消',
}
export interface Book {
  title: string
  steps: Step[]
  changed: string
}
export interface Shelf {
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

export function useStudy(
  info: Catalog,
  initial?: Query,
  resume?: string,
  saved?: string,
  metricKey?: string,
  expectedBatch?: string | null,
) {
  const tracked = info.actions.includes('task:read') && info.actions.includes('task:run')
  const recent = ref<RunNode[]>([])
  const running = ref('')
  const pending = ref<RunNode>()
  const readAt = ref('')
  let generation = 0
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
    generation++
    live = false
  })
  const result = computed(() => report.value?.result)
  const dataset = (metric: Release) =>
    data.value?.modelDefinitions[metric.spec.dataset + '@' + metric.spec.version]
  const metrics = computed(() => executable(library.value,[...steps.value.map(s=>s.query.metric),
    result.value?.query.metric??'',initial?.metric??'',metricKey??'']).filter((m) => dataset(m)))
  const metric = (k: string) => metrics.value.find((m) => key(m) === k)
  const dimensions = (release: Release) =>
    dataset(release)?.fields.filter((f) => ['DIMENSION', 'TIME'].includes(f.role)) ?? []
  const fields = computed(() => (result.value ? dimensions(result.value.metric) : []))
  const field = (k: string) => fields.value.find((f) => f.key === k)?.name ?? k
  const dirty = ref(false)
  const problem = (err: unknown) => {
    if (err instanceof ApiError && [401, 403].includes(err.status)) {
      report.value = book.value = shelf.value = data.value = library.value = undefined
      recent.value = []
      pending.value = undefined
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
    if (!live || busy.value) return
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
    readAt.value = new Date().toLocaleString('zh-CN')
    chart.value = kind
    pending.value = undefined
  }
  async function calculate(q: Query, kind: Chart, parent?: string, batch?: string | null, clarify = false) {
    const seq = ++generation
    const id = submissionId()
    running.value = tracked ? id : ''
    try {
      if (!tracked) {
        if (clarify) {
          pending.value = {
            id: '',
            task: '',
            query: q,
            chart: kind,
            batch: batch ?? null,
            state: 'CLARIFY',
            changed: new Date().toISOString(),
          }
          return
        }
        const answer = await api<Analysis>('studies/run', q)
        if (batch && batch !== answer.result.batch) throw new ApiError(409)
        return live && generation === seq ? { answer, id: undefined } : undefined
      }
      const { node, analysis } = await api<{ node: RunNode; analysis: Analysis | null }>('tasks/run', {
        id,
        parent,
        query: q,
        chart: kind,
        batch,
        clarify,
      })
      if (!live || generation !== seq) return
      recent.value = [node, ...recent.value].slice(0, 100)
      if (!analysis) {
        pending.value = node
        if (node.state === 'CHANGED' || node.state === 'WAITING') {
          report.value = undefined
          warning.value =
            node.state === 'CHANGED'
              ? '批次已变化，请核对日期后按新批次重算。'
              : '该区间缺少完整数据。请等待数据就绪后重试，或调整日期。'
        }
        return
      }
      return { answer: analysis, id }
    } finally {
      if (seq === generation) running.value = ''
    }
  }
  async function stop() {
    const id = running.value
    if (!id) return
    generation++
    running.value = ''
    try {
      await api('tasks/cancel', { id })
      notice.value = '已停止本次分析。'
    } catch (e) {
      problem(e)
    }
  }
  function run(q: Query, kind: Chart = chart.value, clarify = false, batch?: string | null) {
    return attempt(async () => {
      const from = steps.value[cursor.value]
      if (steps.value.length >= 8 && !clarify && JSON.stringify(from?.query) !== JSON.stringify(q))
        throw new Error('当前作品最多保存 8 步。请先保存，再新建分析。')
      const predecessor = pending.value?.state === 'CLARIFY' ? pending.value : undefined
      const response = await calculate(
        q,
        kind,
        predecessor?.id ?? from?.runId,
        batch ?? predecessor?.batch ?? from?.batch,
        clarify,
      )
      if (!response) return
      const { answer, id } = response
      if (!from) title.value = answer.result.metric.spec.name + '分析'
      const next = {
        query: answer.result.query,
        chart: kind,
        parent: from ? cursor.value : null,
        batch: answer.result.batch,
        runId: id,
      }
      if (JSON.stringify(from?.query) !== JSON.stringify(next.query)) {
        steps.value.push(next)
        cursor.value = steps.value.length - 1
        dirty.value = true
      } else Object.assign(from, next, { parent: from.parent })
      apply(answer, kind)
    })
  }
  function jump(index: number, asset?: Asset<Book>) {
    if (asset && dirty.value && !confirm('放弃当前未保存的分析路径并打开所选记录？')) return
    return attempt(async () => {
      const step = (asset?.body.steps ?? steps.value)[index]
      const response = await calculate(step.query, step.chart, step.runId, step.batch)
      if (!response) return
      if (asset) {
        steps.value = asset.body.steps.map((s) => ({ ...s }))
        book.value = asset
        title.value = asset.body.title
        dirty.value = false
      }
      steps.value[index].runId = response.id
      steps.value[index].batch = response.answer.result.batch
      cursor.value = index
      apply(response.answer, step.chart)
    })
  }
  function reopen(node: RunNode) {
    return attempt(() => restore(node))
  }
  async function restore(node: RunNode, follow?: Query) {
    if (node.state === 'CLARIFY') {
      if (!info.dialog) throw new Error('当前无法继续问数，请选择可用指标重新分析。')
      pending.value = node
      report.value = undefined
      return
    }
    const response = await calculate(
      follow ?? node.query,
      node.chart,
      node.id,
      follow ? (expectedBatch ?? node.batch) : node.batch,
    )
    if (!response) return
    const chain = [follow ? recent.value[0] : node]
    while (chain.length < 8) {
      const previous = recent.value.find((n) => n.id === chain[0].parent && n.task === node.task)
      if (!previous) break
      chain.unshift(previous)
    }
    steps.value = chain
      .filter(
        (s, i) =>
          i === chain.length - 1 ||
          (['READY', 'EMPTY'].includes(s.state) &&
            JSON.stringify(s.query) !== JSON.stringify(chain[i + 1].query)),
      )
      .map((s, i) => ({
        query: s.query,
        chart: s.chart,
        batch: s.batch,
        parent: i ? i - 1 : null,
        runId: s.id,
      }))
    cursor.value = steps.value.length - 1
    steps.value[cursor.value].runId = response.id
    steps.value[cursor.value].batch = response.answer.result.batch
    title.value = response.answer.result.metric.spec.name + '分析'
    book.value = undefined
    dirty.value = false
    apply(response.answer, node.chart)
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
        steps: steps.value.map(({ query, chart, parent, batch }) => ({ query, chart, parent, batch })),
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
      const response = await calculate(defaultQuery(m), 'BAR')
      if (!response) return
      const { answer, id } = response
      book.value = undefined
      title.value = m.spec.name + '分析'
      steps.value = [{ query: answer.result.query, chart: 'BAR', batch: answer.result.batch, runId: id }]
      cursor.value = 0
      dirty.value = false
      apply(answer, 'BAR')
    })
  }
  function init() {
    return attempt(async () => {
      const [lib, d, list, history] = await Promise.all([
        api<Library>('metrics'),
        api<Directory>('data'),
        api<Shelf>('studies'),
        tracked ? api<RunNode[]>('tasks') : Promise.resolve([]),
      ])
      if (!live) return
      library.value = lib
      data.value = d
      shelf.value = list
      recent.value = history
      if (resume) {
        const node = history.find((n) => n.id === resume)
        if (!node) throw new Error('原任务已不可用，请重新选择指标。')
        return restore(node, initial)
      }
      if (saved) {
        const item = list.items.find((a) => a.id === saved)
        if (!item) throw new Error('作品不可用，请核对权限和版本。')
        const last = item.body.steps.at(-1)!
        const res = await calculate(last.query, last.chart, undefined, last.batch)
        if (!res) return
        steps.value = item.body.steps.map((s) => ({ ...s }))
        cursor.value = steps.value.length - 1
        steps.value[cursor.value].runId = res.id
        book.value = item
        title.value = item.body.title
        return apply(res.answer, last.chart)
      }
      const m = initial ? metric(initial.metric) : metricKey ? metric(metricKey) : metric('NET@2')
      if (!initial && !metricKey && !m && metrics.value.length) return
      if (!m) throw new Error('暂无匹配的已发布指标，请检查数据集授权及指标版本。')
      const response = await calculate(initial ?? defaultQuery(m), 'BAR', undefined, expectedBatch)
      if (!response) return
      const { answer, id } = response
      steps.value = [{ query: answer.result.query, chart: 'BAR', batch: answer.result.batch, runId: id }]
      cursor.value = 0
      title.value = m.spec.name + '分析'
      apply(answer, 'BAR')
    })
  }
  init()
  return {
    recent,
    running,
    readAt,
    pending,
    reopen,
    stop,
    problem,
    attempt,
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
