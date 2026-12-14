<script setup lang="ts">
import { computed, ref } from 'vue'
import { api, ApiError } from './sales'
import { fmt, ops, type Result, type Query, type Library } from './metrics'
import type { Directory, Asset } from './data'
import MetricResult from './MetricResult.vue'
import Visual from './Visual.vue'

defineProps<{ studies: boolean }>()
const emit = defineEmits<{ study: [plan: Query] }>()
interface Turn {
  dataset: string
  version: number
  title: string
  query: Query
  batch: string | null
  created: string
  rating: string | null
}
interface History {
  recent: Asset<Turn>[]
  rate: boolean
  model: boolean
}
interface Reply {
  turn: Asset<Turn> | null
  clarify: string | null
  result: Result | null
  chart: string
  suggestions: string[]
}
const history = ref<History>()
const library = ref<Library>()
const data = ref<Directory>()
const dataset = ref('sales')
const question = ref('')
const error = ref('')
const busy = ref(false)
const reply = ref<Reply>()
const result = computed(() => reply.value?.result)
const groupLabel = computed(
  () =>
    result.value?.query.groups
      .map((g) => active.value?.body.published?.fields.find((f) => f.key === g)?.name ?? g)
      .join(' / ') || '合计',
)
const parent = ref<Asset<Turn>>()
const available = computed(
  () => data.value?.datasets.filter((d) => library.value?.current.some((r) => r.spec.dataset === d.id)) ?? [],
)
const active = computed(() => available.value.find((d) => d.id === dataset.value))
const hints = computed(() => {
  if (reply.value?.suggestions.length) return reply.value.suggestions
  const fields = active.value?.body.published?.fields ?? []
  const group =
    fields.find((f) => f.key === 'region') ?? fields.find((f) => f.role === 'DIMENSION' || f.role === 'TIME')
  const when = fields.some((f) => f.role === 'TIME') ? '上周' : ''
  return (
    library.value?.current
      .filter((r) => r.spec.dataset === dataset.value)
      .slice(0, 4)
      .map((r) => when + r.spec.name + (group ? '按' + group.name + '拆分' : '')) ?? []
  )
})
function reset(item?: Asset<Turn>) {
  if (item) dataset.value = item.body.dataset
  parent.value = item
  reply.value = undefined
  question.value = error.value = ''
}
async function perform(job: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await job()
  } catch (e) {
    const code = e instanceof ApiError ? e.status : 0
    if ([401, 403].includes(code)) {
      reset()
      history.value = library.value = data.value = undefined
    }
    error.value =
      code === 409
        ? '批次、版本或可用日期已变化，请新建对话。'
        : code === 400
          ? '暂不能理解这些条件，请参考下方示例。'
          : e instanceof ApiError
            ? e.message
            : '加载失败'
  } finally {
    busy.value = false
  }
}
function load() {
  perform(async () => {
    const [h, lib, d] = await Promise.all([
      api<History>('dialog'),
      api<Library>('metrics'),
      api<Directory>('data'),
    ])
    history.value = h
    library.value = lib
    data.value = d
    dataset.value = available.value[0]?.id ?? ''
  })
}
function ask(text: string) {
  if (!text.trim() || !active.value) return
  const input = {
    dataset: dataset.value,
    version: active.value.body.version,
    question: text.trim(),
    parent: parent.value?.id,
  }
  perform(async () => {
    reply.value = undefined
    const answer = await api<Reply>('dialog/ask', input)
    reply.value = answer
    if (answer.turn) {
      question.value = ''
      parent.value = answer.turn
      history.value!.recent = [answer.turn, ...history.value!.recent].slice(0, 40)
    }
  })
}
function rate(rating: string) {
  const turn = parent.value!
  perform(async () => {
    const updated = await api<Asset<Turn>>('dialog/rate', { id: turn.id, revision: turn.revision, rating })
    parent.value = updated
    history.value!.recent = history.value!.recent.map((r) => (r.id === turn.id ? updated : r))
  })
}
load()
</script>

<template>
  <main class="center wrap" :aria-busy="busy">
    <div class="head">
      <div>
        <h1>智能问数</h1>
        <p>
          {{
            history?.model
              ? '大模型解析问题，查询服务按授权计算。请勿输入敏感信息。'
              : '本地模板模式，请使用示例问句。'
          }}
        </p>
      </div>
      <div class="controls">
        <select aria-label="问数数据集" v-model="dataset" :disabled="busy" @change="reset()">
          <option v-for="d in available" :key="d.id" :value="d.id">{{ d.body.published?.name }}</option>
        </select>
        <button :disabled="busy" @click="reset()">新建对话</button>
      </div>
    </div>
    <p v-if="error" role="alert">{{ error }} <button v-if="!history" @click="load">重新加载</button></p>
    <p v-if="history && !active">暂无获准问数的已发布指标。</p>
    <template v-if="active">
      <section class="sheet askbox">
        <p v-if="parent">
          当前上下文 · {{ parent.body.title }} · {{ parent.body.query.start ?? '全部日期' }}
          {{ parent.body.query.end ? '至 ' + parent.body.query.end + '（不含）' : '' }}
        </p>
        <form @submit.prevent="ask(question)">
          <input
            aria-label="分析问题"
            v-model="question"
            :disabled="busy"
            maxlength="180"
            :placeholder="parent ? '继续追问，例如只看线上' : '输入一个包含指标的问题'"
          />
          <button class="primary" :disabled="busy || !question.trim()">{{ busy ? '查询中…' : '发送' }}</button>
        </form>
        <p v-if="reply?.clarify" role="status">{{ reply.clarify }}</p>
        <div class="hints">
          <button v-for="s in hints" :key="s" :disabled="busy" @click="ask(s)">{{ s }}</button>
        </div>
      </section>
      <section v-if="result && reply" class="answer">
        <h2>
          {{ result.metric.spec.name }} ·
          <template v-if="result.metric.spec.unit === '分' && result.total.value != null"
            >{{ fmt(result.total.value / 1000000, ' 万元') }}（{{ fmt(result.total.value, ' 分') }}）</template
          ><template v-else>{{ fmt(result.total.value, result.metric.spec.unit) }}</template>
        </h2>
        <p>
          {{ result.metric.spec.meaning }} · {{ ops[result.metric.spec.op] }} · {{ groupLabel }} ·
          {{ Object.values(result.query.filters).join(' / ') || '全部授权范围' }}
        </p>
        <Visual
          v-if="['BAR', 'LINE'].includes(reply.chart) && result.rows.length"
          :result="result"
          :kind="reply.chart"
        />
        <button v-if="studies" class="primary" @click="emit('study', result.query)">进入深度分析</button>
        <MetricResult :result="result" />
        <div v-if="history?.rate" class="hints">
          结果反馈
          <button
            v-for="r in ['正确', '指标错误', '条件错误', '结果有误', '其他']"
            :key="r"
            :aria-pressed="parent?.body.rating === r"
            :disabled="busy"
            @click="rate(r)"
          >
            {{ r }}
          </button>
        </div>
      </section>
      <details v-if="history?.recent.length" class="sheet askbox">
        <summary>我的问数历史（{{ history.recent.length }}）</summary>
        <p>选择一条记录继续追问。历史只保存解析后的条件，不保存问题原文和结果。</p>
        <button class="turn" v-for="item in history.recent" :key="item.id" :disabled="busy" @click="reset(item)">
          {{ item.body.title }} · {{ new Date(item.body.created).toLocaleString('zh-CN') }} {{ item.body.rating }}
        </button>
      </details>
    </template>
  </main>
</template>

<style scoped>
.askbox {
  padding: 20px;
  margin-bottom: 22px;
}
.askbox form {
  display: flex;
  gap: 12px;
}
.askbox input {
  flex: 1;
  min-width: 0;
}
.askbox p,
.answer p {
  margin: 0 0 14px;
  font-size: 13px;
}
.hints {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
  font-size: 13px;
  margin: 14px 0 0;
}
.hints button,
.turn {
  font-size: 13px;
  padding: 7px 12px;
}
.hints [aria-pressed='true'] {
  background: #246b51;
  color: white;
}
.answer {
  margin: 20px 0;
}
.answer h2 {
  margin-bottom: 8px;
}
.turn {
  display: block;
  margin-top: 8px;
  text-align: left;
}
summary {
  cursor: pointer;
}
</style>
