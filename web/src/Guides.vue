<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { Asset } from './data'
import { api, type Catalog } from './sales'
import { key, type Library, type Query } from './metrics'
import { amount, period, type Step, type Shelf, type Analysis } from './studio/study'
const props = defineProps<{ info: Catalog; library?: Library; shelf?: Shelf; review: boolean }>()
const emit = defineEmits<{ open: [q: Query] }>()
const types = { KNOWLEDGE: '业务知识', SKILL: '分析技能', RECOMMEND: '部门推荐' }
const status = { PENDING: '待复核', PUBLISHED: '已发布', RETURNED: '已退回', DISABLED: '已停用' }
type Kind = keyof typeof types
const search = ref(''),
  category = ref(''),
  explanation = ref(''),
  terms = ref(''),
  example = ref('')
interface Guide {
  evidence?: string
  article?: { terms: string[]; explanation: string; example?: string }
  title: string
  source: string
  metric: string
  model: string
  kind: Kind
  status: keyof typeof status
  steps: Step[]
}
const list = ref<{ items: Asset<Guide>[]; review: boolean; reviewable: string[] }>()
const kind = ref<Kind>('KNOWLEDGE')
const creating = ref(false)
const metric = ref('')
const study = ref('')
const name = ref('')
const source = ref('')
const lines = ref<string[]>([])
const busy = ref(false)
const error = ref('')
const message = ref('')
const running = ref('')
const output = ref<Analysis[]>([])
const available = computed(() =>
  list.value?.items
    .filter(
      ({ body: g }) =>
        (!category.value || g.kind === category.value) &&
        [g.title, g.source, g.metric, g.article?.explanation, g.article?.example, ...(g.article?.terms ?? [])]
          .join(' ')
          .toLowerCase()
          .includes(search.value.trim().toLowerCase()),
    )
    .filter((x) => (props.review ? list.value?.reviewable.includes(x.id) && x.body.status === 'PENDING' : true)),
)
const has = (c: string) => props.info.actions.includes(c)
const selected = computed(() => props.shelf?.items.find((a) => a.id === study.value))
async function perform(action?: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = message.value = ''
  try {
    if (action) await action()
    list.value = await api('guides')
  } catch (e) {
    output.value = []
    list.value = undefined
    error.value = e instanceof Error ? e.message : '操作失败'
  } finally {
    busy.value = false
  }
}
watch(
  () => props.review,
  () => {
    creating.value = false
    output.value = []
    perform()
  },
  { immediate: true },
)
async function extract(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0]
  lines.value = []
  if (!file) return
  if (!/\.(md|txt)$/i.test(file.name) || file.size > 65536) {
    error.value = '请选择 64 KiB 以内的文本或 Markdown 文档。'
    return
  }
  const text = await file.text()
  lines.value = text
    .split(/\r?\n\s*\r?\n|(?=^#{1,5} )/m)
    .map((l) => l.trim())
    .filter((l) => l && l.length <= 3000)
    .slice(0, 40)
  source.value = file.name.slice(0, 64)
  if (lines.value.length) choose(lines.value[0])
  message.value = '请选择一条候选说明并人工核对。仅提交选中的文字和来源。'
}
function choose(line: string) {
  explanation.value = line
  name.value = line
    .split('\n')[0]
    .replace(/^#+\s*/, '')
    .slice(0, 64)
}
function submit() {
  perform(async () => {
    await api('guides/submit', {
      kind: kind.value,
      article:
        kind.value === 'KNOWLEDGE'
          ? {
              explanation: explanation.value.trim() || name.value.trim(),
              terms: terms.value
                .split(/[,，、]/)
                .map((s) => s.trim())
                .filter(Boolean),
              example: example.value.trim(),
            }
          : undefined,
      title: name.value.trim(),
      source: source.value.trim(),
      metric: metric.value,
      study: selected.value?.id,
      revision: selected.value?.revision,
    })
    creating.value = false
    name.value = source.value = terms.value = explanation.value = example.value = ''
    lines.value = []
    message.value = '已提交，等待另一位有权限的人员复核。'
  })
}
function audit(item: Asset<Guide>, action: keyof typeof status) {
  perform(async () => {
    await api('guides/review', { id: item.id, revision: item.revision, status: action })
    output.value = []
    message.value = status[action]
  })
}
function execute(item: Asset<Guide>) {
  perform(async () => {
    running.value = item.id
    output.value = []
    output.value = await api<Analysis[]>('guides/run', { id: item.id, revision: item.revision })
  })
}
</script>
<template>
  <section class="sheet guides" v-if="!review || available?.length || search || category || error || message">
    <div class="line">
      <h2>{{ review ? '指引复核' : '业务知识与复用' }}</h2>
      <button v-if="!review && has('guide:submit')" @click="creating = !creating">
        {{ creating ? '收起' : '提交指引' }}
      </button>
    </div>
    <p role="alert" v-if="error">{{ error }} <button @click="perform()">重新加载</button></p>
    <p role="status" v-if="message">{{ message }}</p>
    <div class="controls" v-if="list?.items.length">
      <input type="search" v-model="search" aria-label="检索知识库" placeholder="查术语、来源、正文或指标" />
      <select v-model="category" aria-label="筛选知识类型">
        <option value="">全部类型</option>
        <option v-for="(v, k) in types" :key="k" :value="k">{{ v }}</option>
      </select>
      <small>{{ available?.length ?? 0 }} 条</small>
    </div>
    <form v-if="creating" @submit.prevent="submit">
      <select aria-label="指引类别" v-model="kind">
        <option
          v-for="(text, k) in types"
          :key="k"
          :value="k"
          :disabled="(k === 'RECOMMEND' && !info.organization) || (k === 'SKILL' && !shelf?.items.length)"
        >
          {{ text }}
        </option>
      </select>
      <select v-if="kind === 'SKILL'" v-model="study" aria-label="待发布路径" required>
        <option value="" disabled>选择自己的分析路径</option>
        <option v-for="s in shelf?.items" :key="s.id" :value="s.id">{{ s.body.title }} · v{{ s.revision }}</option>
      </select>
      <select v-else v-model="metric" required aria-label="适用指标">
        <option value="" disabled>选择指标版本</option>
        <option v-for="m in library?.current" :key="key(m)" :value="key(m)">
          {{ m.spec.name }} · {{ key(m) }}
        </option>
      </select>
      <input required maxlength="64" placeholder="知识说明或技能名称" v-model="name" />
      <input required maxlength="64" placeholder="来源及依据" v-model="source" />
      <template v-if="kind === 'KNOWLEDGE'">
        <label>从本机文档选取 <input type="file" accept=".md,.txt" @change="extract" /></label>
        <textarea
          rows="5"
          maxlength="3000"
          placeholder="业务定义、适用条件与例外情况"
          aria-label="知识正文"
          v-model="explanation"
        ></textarea>
        <input v-model="terms" placeholder="问数同义词，用逗号分隔" maxlength="400" />
        <input v-model="example" placeholder="适用问法示例" maxlength="180" />
        <select
          v-if="lines.length"
          @change="choose(($event.target as HTMLSelectElement).value)"
          aria-label="候选说明"
        >
          <option v-for="(l, i) in lines" :key="i" :value="l">{{ l.slice(0, 64) }}</option>
        </select>
      </template>
      <button class="primary" :disabled="busy">提交指引复核</button>
    </form>
    <p v-if="!available?.length && !review">可提交指标说明、常用数据推荐，或将保存的分析路径提交为技能。</p>
    <article v-for="g in available" :key="g.id">
      <b>{{ types[g.body.kind] }} · {{ g.body.title }}</b>
      <p>{{ status[g.body.status] }} · {{ g.body.metric }} · {{ g.body.model }} · 依据 {{ g.body.source }}</p>
      <template v-if="g.body.article">
        <p v-if="g.body.evidence">{{ g.body.evidence }}</p>
        <p style="white-space: pre-wrap; overflow-wrap: anywhere">{{ g.body.article.explanation }}</p>
        <div class="controls">
          <b v-for="term in g.body.article.terms" :key="term">{{ term }}</b>
        </div>
        <p v-if="g.body.article.example">推荐问法 · {{ g.body.article.example }}</p>
      </template>
      <p v-for="(step, i) in g.body.steps" :key="i">
        {{ i + 1 }}. {{ step.query.metric }} · {{ period(step.query) }} · {{ step.query.compare }} ·
        {{ step.query.groups.join(' / ') || '合计' }} ·
        {{ Object.values(step.query.filters).join(' / ') || '本人授权范围' }} → {{ step.chart }}
      </p>
      <div class="controls">
        <template v-if="review">
          <button :disabled="busy" @click="audit(g, 'RETURNED')">退回指引</button>
          <button :disabled="busy" @click="audit(g, 'PUBLISHED')">复核发布</button>
        </template>
        <template v-if="!review && g.body.status === 'PUBLISHED'">
          <button v-if="has('guide:run') && g.body.kind === 'SKILL'" :disabled="busy" @click="execute(g)">
            按以上条件执行
          </button>
          <button v-if="list?.reviewable.includes(g.id)" :disabled="busy" @click="audit(g, 'DISABLED')">
            停用指引
          </button>
        </template>
      </div>
      <template v-if="running === g.id">
        <button v-for="(a, i) in output" :key="i" @click="emit('open', a.result.query)">
          第 {{ i + 1 }} 步 · {{ amount(a.result.total.value, a.result.metric.spec.unit) }} · 继续分析
        </button>
      </template>
    </article>
  </section>
</template>
<style scoped>
.guides {
  margin: 16px 0;
  padding: 18px 22px;
  overflow-wrap: anywhere;
}
form {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin: 14px 0;
}
form > * {
  max-width: 100%;
  min-width: 0;
}
article {
  font-size: 14px;
  padding: 14px 0;
  border-top: 1px solid var(--border);
}
article p {
  margin: 6px 0;
}
</style>
