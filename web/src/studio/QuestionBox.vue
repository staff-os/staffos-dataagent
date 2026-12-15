<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, ApiError, type Catalog } from '../sales'
import { shift, key, type Query, type Release, type Result } from '../metrics'
import type { RunNode } from './study'
const props = defineProps<{
  info: Catalog
  result?: Result
  pending?: RunNode
  metrics: Release[]
  canContinue: boolean
  busy: boolean
  end?: string
}>()
const emit = defineEmits<{
  run: [query: Query, clarify: boolean, batch?: string | null]
  reset: [release: Release]
  subscribe: [plan: Query, cycle: string]
  denied: [e: ApiError]
}>()
type Reference = { kind: string; title: string; source: string; metric: string; status: string }
const refs = ref<Reference[]>([])
const calendar = ref<{ available: boolean; enabled: boolean }>()
const evidence = ref<{ source: string; description: string }>()
const has = (c: string) => props.info.actions.includes(c)
if (has('guide:read'))
  api<{ items: { body: Reference }[] }>('guides')
    .then((r) => {
      refs.value = r.items.map((g) => g.body).filter((x) => x.status === 'PUBLISHED')
    })
    .catch(() => {
      refs.value = []
    })
if (has('calendar:read'))
  api<typeof calendar.value>('calendar')
    .then((r) => (calendar.value = r))
    .catch(() => {
      calendar.value = undefined
    })
async function toggle() {
  try {
    calendar.value = await api('calendar/enable', { enabled: !calendar.value?.enabled })
    evidence.value = undefined
  } catch (e) {
    evidence.value = undefined
    if (e instanceof ApiError && [401, 403].includes(e.status)) emit('denied', e)
    hint.value = '活动日历不可用，仍可核对当前分析。'
  }
}
async function verify() {
  const q = props.result?.query
  if (
    !q?.start ||
    !q.end ||
    !confirm('将仅发送日期区间 ' + q.start + ' 至 ' + q.end + '（不含）给只读活动日历，是否继续？')
  )
    return
  loading.value = true
  evidence.value = undefined
  try {
    const answer = await api<{ source: string; description: string }>('calendar/call', q)
    if (props.result?.query === q) evidence.value = answer
  } catch (e) {
    evidence.value = undefined
    if (e instanceof ApiError && [401, 403].includes(e.status)) emit('denied', e)
    hint.value = '未取得活动证据。保留原有收退款分析，不能断定促销影响。'
  } finally {
    loading.value = false
  }
}
const question = ref('')
const hint = ref('')
const loading = ref(false)
const choosing = ref(false)
const options = ref<Release[]>([])
const current = computed(() =>
  props.pending?.state === 'CLARIFY' ? props.pending.query : props.result?.query,
)
const active = computed(() => props.metrics.find((m) => key(m) === current.value?.metric))
const salesOptions = computed(() => props.metrics.filter((m) => ['NET@2', 'PAID@1'].includes(key(m))))
watch(
  () => props.pending,
  (node) => {
    if (node?.state === 'CLARIFY') options.value = salesOptions.value
  },
  { immediate: true },
)
watch(
  () => props.result,
  () => {
    evidence.value = undefined
    hint.value = ''
    options.value = []
    choosing.value = false
  },
)
function select(m: Release) {
  const q = current.value
  const previous = active.value
  if (
    !q ||
    !previous ||
    m.spec.dataset !== previous.spec.dataset ||
    m.spec.version !== previous.spec.version
  ) {
    if (q && !confirm('切换数据来源将另开分析。原日期、分组和筛选无法直接沿用，是否继续？')) return
    emit('reset', m)
  } else emit('run', { ...q, metric: key(m) }, false)
  question.value = ''
  choosing.value = false
  options.value = []
}
function suggest(text: string) {
  question.value = text
  ask()
}
async function ask() {
  const initial = props.result
  const text = question.value.trim()
  const q = current.value
  const m = active.value
  if (!q || !m || !text || loading.value || props.busy) return
  hint.value = ''
  options.value = []
  if (text.startsWith('@')) {
    choosing.value = true
    return
  }
  if (
    m.spec.dataset === 'sales' &&
    /促销|广告|活动|价格|客流/.test(text) &&
    /是否|因为|导致|原因|影响|有关|为什么/.test(text)
  ) {
    hint.value = '收退款记录只能解释差额。判断促销是否影响销售，还需活动日期、覆盖渠道及可比期间数据。'
    return
  }
  if (/订阅|提醒/.test(text)) {
    if (!props.info.reports || !props.info.actions.includes('report:subscribe')) {
      hint.value = '当前账号没有订阅许可。'
      return
    }
    emit('subscribe', q, /月/.test(text) ? 'MONTH' : /每天|每日/.test(text) ? 'DAY' : 'WEEK')
    return
  }
  if (!props.canContinue) {
    hint.value = '多维或自定义筛选请在下方调整，已保留全部条件。'
    return
  }
  const simple = text.match(
    /^(上周)?(.+?)(为什么下降了?|多少|是多少|按区域拆分|比前一周少多少，哪个区域影响最大)?[？?]?$/,
  )
  if (simple) {
    const name = simple[2]
    const candidates = props.metrics.filter(
      (r) =>
        r.spec.dataset === m.spec.dataset &&
        r.spec.version === m.spec.version &&
        [r.spec.name, ...r.spec.aliases].includes(name),
    )
    const ambiguous = m.spec.dataset === 'sales' && name === '销售额' && salesOptions.value.length > 1
    if ((ambiguous || candidates.length === 1) && (!simple[1] || (props.end && q.time))) {
      const next = { ...q }
      if (simple[1] && props.end) {
        next.start = shift(props.end, -7)
        next.end = props.end
        next.compare = 'PREVIOUS'
      }
      if (/区域|为什么/.test(text) && m.spec.dataset === 'sales' && props.info.regions.length)
        next.groups = ['region']
      if (ambiguous) {
        options.value = salesOptions.value
        emit('run', next, true)
      } else {
        emit('run', { ...next, metric: key(candidates[0]) }, false)
        question.value = ''
      }
      return
    }
  }
  loading.value = true
  try {
    const reply = await api<{ result: Result | null; clarify?: string }>('dialog/ask', {
      dataset: m.spec.dataset,
      version: m.spec.version,
      question: text,
      context: { query: q, batch: props.result?.batch },
    })
    if (initial !== props.result) return
    if (!reply.result) {
      hint.value = reply.clarify || '请明确指标或选择下方条件。'
      return
    }
    const next = reply.result.query
    if (
      Object.keys(q.filters).some((k) => next.filters[k] !== q.filters[k]) ||
      next.start !== q.start ||
      next.end !== q.end ||
      next.metric !== q.metric ||
      next.compare !== q.compare ||
      next.groups.join() !== q.groups.join()
    ) {
      const name = reply.result.metric.spec.name
      if (
        !confirm(
          '请核对变更后的条件：' +
            name +
            '，' +
            (next.start ?? '全部日期') +
            ' 至 ' +
            (next.end ?? '') +
            '，' +
            (next.groups.join(' / ') || '合计') +
            '，' +
            (Object.values(next.filters).join(' / ') || '全部授权范围') +
            '。是否重算？',
        )
      )
        return
    }
    emit('run', next, false, reply.result.batch)
    question.value = ''
  } catch (e) {
    if (e instanceof ApiError && !e.questionScope && [401, 403].includes(e.status)) emit('denied', e)
    hint.value = e instanceof Error ? e.message : '问数服务暂时不可用，请手动选择条件。'
  } finally {
    loading.value = false
  }
}
const candidates = computed(() => {
  const term = question.value.startsWith('@') ? question.value.slice(1).trim() : ''
  const recommended = (m: Release) => refs.value.some((g) => g.kind === 'RECOMMEND' && g.metric === key(m))
  return [...props.metrics]
    .sort((a, b) => Number(recommended(b)) - Number(recommended(a)))
    .filter((m) => [m.spec.name, ...m.spec.aliases, m.spec.dataset].some((s) => s.includes(term)))
})
</script>
<template>
  <section class="sheet prompts" :aria-busy="loading">
    <form v-if="result" @submit.prevent="ask">
      <button type="button" :aria-expanded="choosing" @click="choosing = !choosing">@ 选数据</button>
      <input
        v-model="question"
        aria-label="分析问题"
        maxlength="180"
        placeholder="输入问题，或在当前结果上追问"
        @input="choosing = question.startsWith('@')"
      />
      <button class="primary" :disabled="busy || loading || !question.trim()">
        {{ loading ? '解析中…' : '提问' }}
      </button>
    </form>
    <div v-if="choosing" class="choices">
      <button v-for="m in candidates" :key="key(m)" :disabled="busy" @click="select(m)">
        {{ m.spec.name }} · {{ m.spec.dataset }} v{{ m.spec.version }}<small>{{ m.spec.meaning }}</small>
      </button>
      <p v-if="!candidates.length">没有匹配的可用指标，可在待办中申请数据。</p>
    </div>
    <div v-else-if="options.length" class="choices">
      <b>需要扣除退款吗？</b>
      <button v-for="m in options" :key="key(m)" :disabled="busy" @click="select(m)">
        {{ m.spec.name }}<small>{{ m.spec.meaning }}</small>
      </button>
    </div>
    <div class="examples-inline" v-else-if="result && !hint">
      <span>接着问</span>
      <button
        v-for="v in (active?.spec.dataset === 'sales' ? [...info.regions, ...info.channels] : [])
          .filter((v) => !Object.values(result!.query.filters).includes(v))
          .slice(0, 3)"
        :key="v"
        :disabled="busy || loading || !canContinue"
        @click="suggest('只看' + v)"
      >
        只看{{ v }}
      </button>
      <button v-if="active?.spec.dataset === 'sales'" @click="suggest('是否与促销有关？')">
        是否与促销有关？
      </button>
      <button v-if="info.reports && info.actions.includes('report:subscribe')" @click="suggest('每周提醒我')">
        每周提醒我
      </button>
    </div>
    <p v-if="hint" role="status">{{ hint }}</p>
    <p v-for="g in refs.filter((r) => r.kind === 'KNOWLEDGE' && r.metric === current?.metric)" :key="g.title">
      {{ g.title }} · 依据 {{ g.source }} · {{ g.metric }}
    </p>
    <div class="examples-inline" v-if="calendar?.available && current?.time">
      <button v-if="has('calendar:enable')" :disabled="loading" @click="toggle">
        {{ calendar.enabled ? '停用' : '启用' }}活动日历
      </button>
      <button v-if="calendar.enabled && has('calendar:call')" :disabled="loading" @click="verify">
        核对活动日期
      </button>
      <span v-if="evidence">{{ evidence.description }} · 依据 {{ evidence.source }} · 仅作线索</span>
    </div>
  </section>
</template>
<style scoped>
.prompts {
  margin-bottom: 16px;
  padding: 10px 14px 4px;
  box-shadow:
    0 2px 4px #14281d05,
    0 6px 19px #14281d05;
}
form,
.examples-inline,
.choices {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
form input {
  flex: 1;
  min-width: 95px;
  min-height: 42px;
}
.prompts button {
  min-height: 40px;
}
.examples-inline {
  gap: 2px;
  font-size: 13px;
  color: var(--muted);
}
.examples-inline span {
  padding: 0 8px;
}
.examples-inline button {
  font-size: 13px;
  border-color: transparent;
  background: transparent;
  color: var(--accent);
  padding: 6px 10px;
}
.examples-inline button:hover {
  background: var(--wash);
}
.choices {
  max-height: 230px;
  overflow: auto;
  padding: 10px 0;
  font-size: 14px;
}
.choices button {
  text-align: left;
}
.choices small {
  display: block;
  color: var(--muted);
}
@media (max-width: 530px) {
  form {
    gap: 5px;
  }
  form button {
    padding: 7px;
    font-size: 13px;
  }
  .examples-inline span {
    display: none;
  }
}
</style>
