<script setup lang="ts">
import { ref, computed } from 'vue'
import { api, ApiError, submissionId } from './sales'
import { executable, key, type Query, type Library, type Result } from './metrics'
import type { Asset, Directory } from './data'
import SourceVerification from './SourceVerification.vue'
import MetricResult from './MetricResult.vue'
import Visual from './Visual.vue'

import { period } from './studio/study'
const props = defineProps<{
  expectedBatch?: string | null
  origin?: string
  initial?: Query
  studies: boolean
  cycle?: string
  selectedId?: string
  notice?: boolean
}>()
const emit = defineEmits<{ study: [query: Query, batch?: string | null, parent?: string] }>()
const fixed = ref(props.initial)
const cycles = { DAY: '日报', WEEK: '周报', MONTH: '月报' }
interface Template {
  title: string
  metric: string
  group: string
  time: string
  cycle: keyof typeof cycles
  threshold: number
  filters?: Record<string, string>
}
interface Sub {
  template: Template
  enabled: boolean
  hour: number
}
interface Settings {
  subscriptions: Asset<Sub>[]
  notices: { id: string; revision: number; due: string }[]
  export: boolean
  subscribe: boolean
}
interface Input {
  batch?: string | null
  plan?: Query
  template?: Template
  subscription?: string
  due?: string
}
interface Report {
  title: string
  summary: string
  evidence: string[]
  anomaly: boolean
  result: Result
}
const settings = ref<Settings>()
const lib = ref<Library>()
const directory = ref<Directory>()
const report = ref<Report>()
const input = ref<Input>()
const busy = ref(false)
const error = ref('')
const status = ref('')
const hour = ref(9)
const editing = ref<Asset<Sub>>()
const preview = ref<{ subscription: Sub; submission: string }>()
function editSub(s: Asset<Sub>) {
  editing.value = s
  fixed.value = undefined
  form.value = { ...s.body.template, filters: { ...s.body.template.filters } }
  hour.value = s.body.hour
  input.value = report.value = undefined
  status.value = '正在修改周期模板，确认后生效。'
}
function prepare() {
  preview.value = {
    subscription: {
      template: { ...form.value, filters: { ...form.value.filters } },
      enabled: true,
      hour: hour.value,
    },
    submission: submissionId(),
  }
}
function remove(s: Asset<Sub>) {
  if (!confirm('取消这项订阅及其站内提醒？')) return
  perform(async () => {
    await api('reports/subscribe', { id: s.id, revision: s.revision, remove: true })
    if (editing.value?.id === s.id) editing.value = undefined
    await refresh()
    status.value = '已取消订阅。'
  })
}
const form = ref<Template>({
  title: '销售分析周报',
  metric: 'NET@2',
  group: 'region',
  time: 'posted_day',
  cycle: 'WEEK',
  threshold: 20,
})
const choices = computed(()=>executable(lib.value,[form.value.metric]))
const selected = computed(() => choices.value.find((m) => key(m) === form.value.metric))
const fields = computed(
  () =>
    directory.value?.modelDefinitions[selected.value?.spec.dataset + '@' + selected.value?.spec.version]
      ?.fields ?? [],
)
const dates = computed(() => fields.value.filter((f) => f.role === 'TIME'))
const dims = computed(() => fields.value.filter((f) => f.role === 'DIMENSION'))
function defaults() {
  form.value.filters = {}
  form.value.group = dims.value[0]?.key ?? ''
  form.value.time = dates.value[0]?.key ?? ''
  title()
}
function title() {
  form.value.title = (selected.value?.spec.name ?? '经营分析') + cycles[form.value.cycle]
}
async function perform(job: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = status.value = ''
  try {
    await job()
  } catch (e) {
    if (e instanceof ApiError && [401, 403].includes(e.status)) {
      settings.value = lib.value = directory.value = report.value = undefined
    }
    error.value =
      e instanceof ApiError && e.status === 409
        ? '数据批次、可用日期或配置已变化。销售验收库仅覆盖两个完整周。'
        : e instanceof ApiError && e.status === 400
          ? '请检查报告配置与订阅时间。'
          : e instanceof ApiError
            ? e.message
            : '无法生成报告。'
  } finally {
    busy.value = false
  }
}
async function refresh() {
  settings.value = await api<Settings>('reports')
}
function load() {
  perform(async () => {
    await refresh()
    lib.value = await api<Library>('metrics')
    directory.value = await api<Directory>('data')
    if (!selected.value && lib.value.current.length) {
      form.value.metric = key(lib.value.current[0])
      defaults()
    }
    if (props.selectedId) {
      const s = settings.value?.subscriptions.find((x) => x.id === props.selectedId)
      if (!s) throw new ApiError(403)
      editSub(s)
      if (props.notice) {
        const n = settings.value?.notices.find((x) => x.id === s.id)
        if (!n) throw new ApiError(409)
        const request = { subscription: s.id, due: n.due }
        report.value = await api<Report>('reports/run', request)
        input.value = request
      }
    }
    if (fixed.value) {
      const q = fixed.value
      form.value.metric = q.metric
      form.value.group = q.groups[0] ?? ''
      form.value.time = q.time ?? ''
      form.value.filters = { ...q.filters }
      form.value.title = ((selected.value?.spec.name ?? '经营') + '分析报告').slice(0, 64)
      if (props.cycle && ['DAY', 'WEEK', 'MONTH'].includes(props.cycle)) {
        form.value.cycle = props.cycle as Template['cycle']
        recurring()
        if (form.value.time && form.value.group) prepare()
        return
      }
      const request = source()
      report.value = await api<Report>('reports/run', request)
      input.value = request
    }
  })
}
function recurring() {
  fixed.value = undefined
  if (!dims.value.some((f) => f.key === form.value.group)) form.value.group = dims.value[0]?.key ?? ''
  if (!form.value.time) form.value.time = dates.value[0]?.key ?? ''
  title()
  report.value = input.value = undefined
  status.value = '已切换为前一完整周期。保留筛选范围，请核对单个拆分维度和周期再订阅。'
}
function source(): Input {
  return {
    template: { ...form.value, filters: { ...form.value.filters } },
    plan: fixed.value,
    batch: fixed.value ? props.expectedBatch : undefined,
  }
}
function generate(req: Input = source()) {
  perform(async () => {
    report.value = undefined
    report.value = await api<Report>('reports/run', req)
    input.value = req
  })
}
function subscribe(s?: Asset<Sub>) {
  perform(async () => {
    const subscription = s ? { ...s.body, enabled: !s.body.enabled } : preview.value!.subscription
    const original = s ?? editing.value
    await api('reports/subscribe', {
      id: original?.id,
      revision: original?.revision ?? 0,
      subscription,
      submission: s ? undefined : preview.value?.submission,
    })
    preview.value = undefined
    editing.value = undefined
    await refresh()
    status.value = subscription.enabled ? '订阅已启用，到期后请在报告中心查看站内提醒。' : '已暂停订阅。'
  })
}
function download(format: string) {
  perform(async () => {
    const response = await fetch('/api/analytics/reports/export', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Analytics-Request': '1' },
      credentials: 'same-origin',
      redirect: 'error',
      cache: 'no-store',
      body: JSON.stringify({ input: input.value, format }),
      signal: AbortSignal.timeout(50000),
    })
    if (!response.ok) throw new ApiError(response.status)
    const a = document.createElement('a')
    a.href = URL.createObjectURL(await response.blob())
    a.download = 'DataAgent-' + report.value!.result.query.end + '.' + format
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 30000)
  })
}
function print() {
  window.print()
}
load()
</script>

<template>
  <main class="center wrap reports">
    <div class="head">
      <div>
        <h1>智能报告</h1>
        <p>按已发布口径生成摘要、异常提示和分组差额。</p>
      </div>
      <button @click="perform(refresh)" :disabled="busy">刷新提醒</button>
    </div>
    <p v-if="error" role="alert">{{ error }} <button v-if="!lib" @click="load">重新加载</button></p>
    <p v-if="status" role="status">{{ status }}</p>
    <template v-if="settings && selected">
      <fieldset class="sheet setup" :disabled="busy">
        <label>报告标题<input v-model.trim="form.title" maxlength="64" /></label>
        <template v-if="fixed">
          <div>
            <b>沿用分析条件</b>
            <p>
              {{ selected.spec.name }} · {{ period(fixed) }} ·
              {{ fixed.groups.map((k) => fields.find((f) => f.key === k)?.name ?? k).join(' / ') || '合计' }}
            </p>
          </div>
          <button v-if="dates.length && dims.length" @click="recurring">转为周期模板</button>
        </template>
        <template v-else>
          <label
            >指标<select v-model="form.metric" @change="defaults">
              <option v-for="r in choices" :key="key(r)" :value="key(r)">{{ r.spec.name }} · v{{r.version}}</option>
            </select></label
          >
          <label
            >模板<select v-model="form.cycle" @change="title">
              <option v-for="(v, k) in cycles" :key="k" :value="k">{{ v }}</option>
            </select></label
          >
          <label
            >时间<select v-model="form.time">
              <option v-for="d in dates" :key="d.key" :value="d.key">{{ d.name }}</option>
            </select></label
          >
          <label
            >拆分维度<select v-model="form.group">
              <option v-for="d in dims" :key="d.key" :value="d.key">{{ d.name }}</option>
            </select></label
          >
        </template>
        <div class="controls" v-if="form.filters && Object.keys(form.filters).length">
          <span v-for="(v, k) in form.filters" :key="k" class="condition"
            >{{ fields.find((f) => f.key === k)?.name ?? k }} · {{ v }}
            <button v-if="!fixed" @click="delete form.filters[k]" aria-label="移除报告筛选">×</button>
          </span>
        </div>
        <label>变动阈值（%）<input type="number" min="1" max="1000" v-model.number="form.threshold" /></label>
        <button class="primary" @click="generate()" :disabled="!fixed && (!form.group || !form.time)">
          生成报告
        </button>
        <template v-if="settings.subscribe && !fixed">
          <label
            >站内提醒（北京时间）<select v-model="hour">
              <option v-for="i in 24" :key="i" :value="i - 1">{{ i - 1 }} 时</option>
            </select></label
          >
          <button @click="prepare" :disabled="!form.group || !form.time">
            {{ editing ? '修改订阅' : '订阅报告' }}
          </button>
          <button v-if="editing" @click="editing = undefined">另建订阅</button>
        </template>
      </fieldset>
      <div class="shade" v-if="preview" @keydown.esc="preview = undefined">
        <section class="editor" role="dialog" aria-modal="true" aria-label="核对订阅">
          <h2>核对订阅</h2>
          <p>
            {{ selected?.spec.name }} · {{ cycles[preview.subscription.template.cycle] }} ·
            上一个完整周期与前一等长区间
          </p>
          <p>拆分维度 · {{ dims.find((f) => f.key === preview?.subscription.template.group)?.name }}</p>
          <p>
            筛选 ·
            {{ Object.values(preview.subscription.template.filters ?? {}).join(' / ') || '全部授权范围' }}
          </p>
          <p>上海时间 {{ preview.subscription.hour }} 时 · 仅站内提醒本人，打开时重新核对权限和数据。</p>
          <p v-if="error" role="alert">{{ error }}</p>
          <div class="actions">
            <button :disabled="busy" @click="preview = undefined">取消</button>
            <button class="primary" :disabled="busy" @click="subscribe()">确认订阅</button>
          </div>
        </section>
      </div>
      <article v-if="report" class="sheet paper">
        <div class="line">
          <h2>{{ report.title }}</h2>
          <div class="controls" v-if="settings.export">
            <button @click="download('docx')" :disabled="busy">Word</button
            ><button @click="download('xlsx')" :disabled="busy">Excel</button>
            <button @click="print">打印 / PDF</button>
          </div>
        </div>
        <p>{{ period(report.result.query) }} · {{ report.result.metric.spec.meaning }}</p>
        <h3>{{ report.summary }}</h3>
        <ol :class="{ alert: report.anomaly }">
          <li v-for="(line, i) in report.evidence" :key="i">{{ line }}</li>
        </ol>
        <Visual
          v-if="report.result.rows.length > 0 && report.result.rows.length <= 15"
          :result="report.result"
          kind="BAR"
        />
        <button
          class="back-analysis"
          v-if="studies"
          @click="emit('study', report.result.query, report.result.batch, fixed ? origin : undefined)"
        >
          带条件返回深度分析
        </button>
        <SourceVerification :result="report.result" />
        <MetricResult :result="report.result" />
      </article>
      <section v-if="settings.subscriptions.length" class="sheet paper subs">
        <h2>我的订阅与站内提醒</h2>
        <div class="line" v-for="s in settings.subscriptions" :key="s.id">
          <div>{{ s.body.template.title }} · {{ cycles[s.body.template.cycle] }} · {{ s.body.hour }} 时</div>
          <button v-if="settings.subscribe" :disabled="busy" @click="editSub(s)">编辑模板</button>
          <button v-if="settings.subscribe" :disabled="busy" @click="remove(s)">取消订阅</button>
          <button v-if="settings.subscribe" :disabled="busy" @click="subscribe(s)">
            {{ s.body.enabled ? '暂停订阅' : '恢复订阅' }}
          </button>
          <button
            v-for="n in settings.notices.filter((n) => n.id === s.id)"
            :key="n.due"
            @click="generate({ subscription: n.id, due: n.due })"
          >
            {{ n.due }} 已到期 · 查看
          </button>
        </div>
      </section>
    </template>
    <p v-else-if="!busy">暂无已授权指标。</p>
  </main>
</template>
<style scoped>
.condition {
  background: var(--wash);
  padding: 8px 12px;
  color: var(--accent);
  font-size: 13px;
}
.back-analysis {
  margin: 12px 0;
}
@media print {
  .back-analysis {
    display: none;
  }
}
.setup,
.paper {
  margin: 0 0 18px;
  padding: 20px;
}
.setup {
  display: flex;
  align-items: flex-end;
  gap: 12px;
  flex-wrap: wrap;
}
.setup label {
  font-size: 13px;
  display: grid;
  gap: 6px;
}
.setup input,
.setup select {
  height: 38px;
  min-width: 105px;
  max-width: 200px;
}
.paper p,
.paper li {
  font-size: 14px;
  line-height: 1.8;
}
.paper .line {
  flex-wrap: wrap;
  margin: 12px 0;
}
.alert li:first-child {
  color: #b44a19;
  font-weight: 600;
}
@media print {
  :global(.side),
  :global(header),
  .setup,
  .subs,
  .head,
  .controls,
  button {
    display: none !important;
  }
  .paper {
    padding: 0;
    border: 0;
  }
  .reports {
    max-width: none !important;
    width: 100%;
    padding: 0 !important;
  }
  .paper :deep(.table) {
    overflow: visible;
  }
  .paper :deep(td),
  .paper :deep(th) {
    font-size: 10px;
    padding: 6px;
    white-space: normal;
  }
}
</style>
