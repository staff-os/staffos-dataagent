<script setup lang="ts">
import { computed, ref } from 'vue'
import { api, ApiError } from './sales'
import { executable, key, fmt, ops, type Result, type Query, type Library } from './metrics'
import type { Directory, Asset } from './data'
import Lesson from './catalog/Lesson.vue'
import SourceVerification from './SourceVerification.vue'
import MetricResult from './MetricResult.vue'
import Visual from './Visual.vue'

const props = defineProps<{
  studies: boolean
  origin?: string
  seed?: Pick<Result, 'batch' | 'query'>
}>()
const context = ref(props.seed)
const origin = ref(props.origin)
const emit = defineEmits<{ study: [plan: Query, batch?: string | null, parent?: string] }>()
interface Turn {
  parent?: string | null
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
  regions: string[]
  channels: string[]
  teach: boolean
  rate: boolean
  model: boolean
}
const lastQuestion = ref('')
interface Reply {
  citation?: {
    title: string
    source: string
    metric: string
    revision: number
    explanation: string
    example?: string
  }
  turn: Asset<Turn> | null
  clarify: string | null
  result: Result | null
  chart: string
  suggestions: string[]
}
const history = ref<History>()
const library = ref<Library>()
const data = ref<Directory>()
const dataset = ref('sales@1')
const question = ref('')
const error = ref('')
const busy = ref(false)
const reply = ref<Reply>()
const result = computed(() => reply.value?.result)
const groupLabel = computed(
  () =>
    result.value?.query.groups.map((g) => active.value?.fields.find((f) => f.key === g)?.name ?? g).join(' / ') ||
    '合计',
)
const parent = ref<Asset<Turn>>()
const previousKey=computed(()=>parent.value?.body.query.metric??context.value?.query.metric)
const retained=computed(()=>library.value?.retained?.find(r=>key(r)===previousKey.value))
const candidates=computed(()=>executable(library.value,[previousKey.value??'']).filter(r=>
  !retained.value||r.code!==retained.value.code||key(r)===previousKey.value))
const available = computed(() =>
  Object.entries(data.value?.modelDefinitions ?? {}).filter(([ref]) =>
    candidates.value.some((r) => r.spec.dataset + '@' + r.spec.version === ref),
  ),
)
const active = computed(() => available.value.find(([ref]) => ref === dataset.value)?.[1])
const ranges = computed(() => {
  const fields = active.value?.fields ?? []
  return [
    { key: 'region', title: '区域', values: history.value?.regions ?? [] },
    { key: 'channel', title: '渠道', values: history.value?.channels ?? [] },
  ].filter(r => r.values.length && fields.some(f => f.key === r.key))
})
const showScope = ref(false)
const examples = computed(() => {
  if (reply.value?.suggestions.length) return reply.value.suggestions
  const fields = active.value?.fields ?? []
  const group =
    fields.find((f) => f.key === 'region') ?? fields.find((f) => f.role === 'DIMENSION' || f.role === 'TIME')
  const when = fields.some((f) => f.role === 'TIME') ? '上周' : ''
  return (
    candidates.value
      .filter((r) => r.spec.dataset + '@' + r.spec.version === dataset.value)
      .slice(0, 4)
      .map((r) => when + r.spec.name + (group ? '按' + group.name + '拆分' : '')) ?? []
  )
})
const hints = computed(() => {
  if (!parent.value) return examples.value
  const filters = ranges.value.flatMap(range => range.values.slice(0, 2).map(value => '只看' + value))
  return Array.from(new Set([...filters,...examples.value])).slice(0, 7)
})
const search = ref('')
const filtered = computed(
  () =>
    history.value?.recent.filter((t) =>
      [t.body.title, t.body.rating, ...Object.values(t.body.query.filters)]
        .join(' ')
        .includes(search.value.trim()),
    ) ?? [],
)
const trail = computed(() => {
  const items: Asset<Turn>[] = []
  let item = parent.value
  while (item && items.length < 40) {
    items.unshift(item)
    const parentId: string | null | undefined = item.body.parent
    item = history.value?.recent.find((t) => t.id === parentId)
  }
  return items
})
const chart = ref('BAR')
function reset(item?: Asset<Turn>) {
  origin.value = undefined
  context.value = undefined
  if (item) dataset.value = item.body.dataset + '@' + item.body.version
  parent.value = item
  if(!item&&!active.value)dataset.value=available.value[0]?.[0]??''
  reply.value = undefined
  showScope.value = false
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
    if (e instanceof ApiError && e.questionScope) {
      error.value = e.message
      showScope.value = true
      return
    }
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
    const origin =
      context.value && executable(lib).find((m) => m.code + '@' + m.version === context.value?.query.metric)
    if (context.value && !origin) {
      context.value = undefined
      throw new ApiError(409)
    }
    dataset.value = origin
      ? origin.spec.dataset + '@' + origin.spec.version
      : (available.value.find(([ref]) => ref === 'sales@1')?.[0] ?? available.value[0]?.[0] ?? '')
  })
}
function ask(text: string) {
  if (!text.trim() || !active.value) return
  const [id, version] = dataset.value.split('@')
  const input = {
    dataset: id,
    version: Number(version),
    question: text.trim(),
    parent: parent.value?.id,
    context: context.value,
  }
  perform(async () => {
    reply.value = undefined
    showScope.value = false
    const answer = await api<Reply>('dialog/ask', input).catch(async (e: unknown) => {
      if (e instanceof ApiError && e.questionScope) {
        // 用当前许可重取历史，只保留仍能打开的追问。范围变化时舍弃旧分析上下文。
        const fresh = await api<History>('dialog')
        const changed = JSON.stringify([fresh.regions,fresh.channels]) !== JSON.stringify([history.value?.regions,history.value?.channels])
        history.value = fresh
        parent.value = fresh.recent.find(t => t.id === parent.value?.id)
        if (changed) {
          origin.value = undefined
          context.value = undefined
        }
      }
      throw e
    })
    lastQuestion.value = input.question
    chart.value = answer.chart
    reply.value = answer
    if (answer.turn) {
      question.value = ''
      context.value = undefined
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
          <option v-for="[ref, def] in available" :key="ref" :value="ref">
            {{ def.name }} · v{{ ref.split('@').at(-1) }}
          </option>
        </select>
        <button :disabled="busy" @click="reset()">新建对话</button>
      </div>
    </div>
    <p v-if="error" role="alert">{{ error }} <button v-if="!history" @click="load">重新加载</button></p>
    <p v-if="history && !active">暂无获准问数的已发布指标。</p>
    <template v-if="active">
      <section class="sheet askbox">
        <p v-if="retained" role="status">正在沿用「{{retained.spec.name}}」v{{retained.version}} 的口径。新建对话可使用当前版本。</p>
        <div v-if="context" class="trail">
          <h2>继续当前分析</h2>
          <p>
            {{ candidates.find((m) => m.code + '@' + m.version === context?.query.metric)?.spec.name }} ·
            {{ context.query.start ?? '全部日期' }}
            {{ context.query.end ? '至 ' + context.query.end + '（不含）' : '' }} ·
            {{ Object.values(context.query.filters).join(' / ') || '授权范围内全部' }}
          </p>
          <div class="hints" v-if="active.fields.some((f) => f.key === 'channel')">
            <button v-for="ch in history?.channels.slice(0, 5)" :key="ch" @click="ask('只看' + ch)" :disabled="busy">
              只看{{ ch }}
            </button>
          </div>
        </div>
        <div class="hints trail" v-if="trail.length">
          <b>追问路径</b>
          <button
            v-for="(item, i) in trail"
            :key="item.id"
            :aria-pressed="item.id === parent?.id"
            :disabled="busy"
            @click="reset(item)"
          >
            {{ i + 1 }} · {{ item.body.title }}
          </button>
        </div>
        <p v-if="parent">
          当前上下文 · {{ parent.body.title }} · {{ parent.body.query.start ?? '全部日期' }}
          {{ parent.body.query.end ? '至 ' + parent.body.query.end + '（不含）' : '' }}
        </p>
        <details v-if="ranges.length" class="ranges" :open="showScope">
          <summary>可用区域与渠道</summary>
          <p v-for="range in ranges" :key="range.key">
            <b>{{ range.title }}</b> {{ range.values.join('、') }}
          </p>
          <p>追问会沿用上次的筛选。需要取消时，请写明「全部区域」或「全部渠道」。</p>
        </details>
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
        <div class="hints" v-if="!context">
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
        <div class="hints" v-if="result.rows.length">
          <button
            v-for="(name, k) in { BAR: '柱形图', LINE: '折线图', TABLE: '只看数据' }"
            :key="k"
            :aria-pressed="chart === k"
            @click="chart = k"
          >
            {{ name }}
          </button>
        </div>
        <Visual v-if="['BAR', 'LINE'].includes(chart) && result.rows.length" :result="result" :kind="chart" />
        <button v-if="studies" class="primary" @click="emit('study', result.query, result.batch, origin)">
          进入深度分析
        </button>
        <SourceVerification :result="result" />
        <MetricResult :result="result" />
        <details v-if="reply?.citation" class="cite" open>
          <summary>知识依据 · {{ reply.citation.title }} · {{ reply.citation.metric }}</summary>
          <p>{{ reply.citation.explanation }}</p>
          <small>来源 {{ reply.citation.source }} · 修订 {{ reply.citation.revision }}</small>
        </details>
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
        <Lesson
          v-if="history?.teach && library && parent && ['正确', '指标错误'].includes(parent.body.rating ?? '')"
          :key="parent.id + parent.revision"
          :id="parent.id"
          :revision="parent.revision"
          :metric="result.query.metric"
          :correct="parent.body.rating === '正确'"
          :question="lastQuestion"
          :library="library"
        />
      </section>
      <details v-if="history?.recent.length" class="sheet askbox">
        <summary>我的问数历史（{{ history.recent.length }}）</summary>
        <p>选择一条记录继续追问。历史只保存解析后的条件，不保存问题原文和结果。</p>
        <input type="search" aria-label="查找问数历史" placeholder="查找指标、筛选值或评价" v-model="search" />
        <p v-if="!filtered.length">没有匹配的记录</p>
        <button class="turn" v-for="item in filtered" :key="item.id" :disabled="busy" @click="reset(item)">
          {{ item.body.title }} · {{ new Date(item.body.created).toLocaleString('zh-CN') }} {{ item.body.rating }}
        </button>
      </details>
    </template>
  </main>
</template>

<style scoped>
.ranges {
  color: var(--muted);
  font-size: 13px;
  overflow-wrap: anywhere;
  margin: .5rem 0;
}
.ranges summary { cursor: pointer; width: fit-content; color: #315d50 }
.ranges[open] { padding: .75rem 1rem; background: #f3f8f7; border-radius: 6px }
.askbox .ranges p { margin: .5rem 0 0; line-height: 1.55 }
.ranges b { margin-right: .65rem; color: var(--text) }
.hints button { max-width: 100%; overflow-wrap: anywhere; white-space: normal }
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
.trail {
  padding-bottom: 12px;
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
