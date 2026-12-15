<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, type Catalog } from '../sales'
import { key, shift, type Result, type Query } from '../metrics'
import { label, amount, signed, period, useStudy, type Chart } from './study'
import QuestionBox from './QuestionBox.vue'
import QueryBar from './QueryBar.vue'
import PublishBoard from './PublishBoard.vue'
import MetricTree from './MetricTree.vue'
import Impact from './Impact.vue'
import Drivers from './Drivers.vue'
import SourceVerification from '../SourceVerification.vue'
import MetricResult from '../MetricResult.vue'
import MetricLineage from '../catalog/MetricLineage.vue'
import Visual from '../Visual.vue'

const props = defineProps<{
  info: Catalog
  expectedBatch?: string | null
  initial?: Query
  resume?: string
  saved?: string
  metricKey?: string
}>()
const emit = defineEmits<{
  ask: [result: Result, parent?: string]
  board: [id: string]
  report: [plan: Query, cycle?: string, batch?: string | null, parent?: string]
  go: [page: 'todo' | 'sources' | 'metrics']
}>()
const publishing = ref(false)
const showActions = ref(false)
const showConditions = ref(false)
const {
  attempt,
  running,
  readAt,
  pending,
  reopen,
  stop,
  problem,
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
  run,
  jump,
  switchChart,
  focus,
  persist,
  start,
  init,
} = useStudy(props.info, props.initial, props.resume, props.saved, props.metricKey, props.expectedBatch)
const mode = ref<'chart' | 'evidence' | 'records'>('chart')
const drill = ref('')
const find = ref('')
const options: Record<Chart, string> = { BAR: '柱形', LINE: '折线', TABLE: '明细' }
const records = computed(
  () => shelf.value?.items.filter((asset) => asset.body.title.includes(find.value.trim())) ?? [],
)
const nextFields = computed(() =>
  fields.value.filter(
    (f) => !result.value?.query.groups.includes(f.key) && !(f.key in (result.value?.query.filters ?? {})),
  ),
)
const next = computed(() => nextFields.value.find((f) => f.key === drill.value))
const canContinue = computed(() => {
  const q = result.value?.query
  return (
    !!q &&
    q.groups.length <= 1 &&
    Object.keys(q.filters).every((k) => ['region', 'channel'].includes(k)) &&
    (!q.time || fields.value.find((f) => f.role === 'TIME')?.key === q.time)
  )
})
function switchMetric(m: import('../metrics').Release) {
  const source = result.value?.metric.spec
  if (source && source.dataset === m.spec.dataset && source.version === m.spec.version && result.value)
    return run({ ...result.value.query, metric: key(m) })
  if (confirm('新来源不能沿用原分组、日期和筛选。是否另开分析？')) start(m)
}
function rate(category: string) {
  const id = steps.value[cursor.value]?.runId
  if (!id || !category) return
  attempt(async () => {
    await api('tasks/feedback', { id, category })
    notice.value = '已记录本次分析的反馈。'
  })
}
function describeChange(value: number) {
  return value === 0 ? '持平' : (value > 0 ? '增加' : '减少') + amount(Math.abs(value), unit.value)
}
const unit = computed(() => result.value?.metric.spec.unit ?? '')
const path = computed(() =>
  steps.value.map((s) => {
    const item = metric(s.query.metric)
    const labels = item ? dataset(item)?.fields : []
    const group = s.query.groups.map((k) => labels?.find((f) => f.key === k)?.name ?? k).join(' × ')
    return [item?.spec.name, ...Object.values(s.query.filters), group || '合计'].join(' / ')
  }),
)
watch(result, () => {
  drill.value =
    nextFields.value.find((f) => ['channel', 'region'].includes(f.key))?.key ?? nextFields.value[0]?.key ?? ''
  mode.value = 'chart'
})
function chooseChart(kind: Chart) {
  mode.value = 'chart'
  switchChart(kind)
}
function dig(labels: (string | null)[]) {
  if (next.value && !busy.value) focus(labels, next.value)
}
</script>

<template>
  <main class="center wrap studio" :aria-busy="busy">
    <div class="head">
      <div>
        <h1>
          深度分析 <small v-if="result?.batch?.startsWith('acceptance-')" class="sample">验收样本</small>
        </h1>
        <p>
          {{ result?.dataset ?? '个人分析' }} · {{ result?.batch ?? '按当前权限读取'
          }}<template v-if="book">　/　{{ book.body.title }} v{{ book.revision }}</template>
        </p>
      </div>
      <button
        class="mobile-toggle"
        aria-controls="analysis-actions"
        :aria-expanded="showActions"
        @click="showActions = !showActions"
      >
        {{ showActions ? '收起操作' : '分析操作' }}
      </button>
      <div class="controls" id="analysis-actions" :class="{ compact: !showActions }">
        <button v-if="info.boardEdit && result" :disabled="busy" class="primary" @click="publishing = true">
          组合成仪表板
        </button>
        <button
          v-if="info.reports && result"
          :disabled="busy"
          @click="emit('report', result.query, '', result.batch, steps[cursor]?.runId)"
        >
          生成分析报告
        </button>
        <button
          v-if="info.dialog && result"
          :disabled="!canContinue || busy"
          :title="canContinue ? '带入指标、日期和当前筛选' : '问数仅支持一个分组及区域、渠道筛选'"
          @click="emit('ask', result, steps[cursor]?.runId)"
        >
          带条件追问
        </button>
        <button @click="mode = mode === 'records' ? 'chart' : 'records'" :aria-pressed="mode === 'records'">
          我的分析（{{ shelf?.items.length ?? 0 }}）
        </button>
        <button v-if="result" @click="start(result.metric)" :disabled="busy">新建分析</button>
      </div>
    </div>
    <QuestionBox
      v-if="info.dialog && (result || pending?.state === 'CLARIFY')"
      :info="info"
      :result="result"
      :pending="pending"
      :metrics="metrics"
      :end="library?.end"
      :can-continue="canContinue"
      :busy="busy"
      @run="(q, c, b) => run(q, chart, c, b)"
      @reset="start"
      @subscribe="(q, c) => emit('report', q, c, result?.batch, steps[cursor]?.runId)"
      @denied="problem"
    />
    <div v-if="running && info.actions.includes('task:cancel')" class="trace">
      <span>正在核对数据…</span><button @click="stop">停止本次分析</button>
    </div>
    <div v-if="pending && pending.state !== 'CLARIFY'" class="trace">
      <span
        >{{ period(pending.query) }} · {{ pending.query.metric }} ·
        {{ pending.batch || '等待可用批次' }}</span
      >
      <button :disabled="busy" @click="reopen(pending)">
        {{ pending.state === 'CHANGED' ? '按新批次重算' : '重试本次分析' }}
      </button>
    </div>
    <div v-if="!result && !busy" class="controls">
      <button v-if="info.actions.includes('request:read')" @click="emit('go', 'todo')">申请数据</button>
      <button v-if="info.manageData" @click="emit('go', 'sources')">接入数据</button>
      <button v-if="info.metricsCenter" @click="emit('go', 'metrics')">查看指标</button>
    </div>
    <p v-if="warning" role="alert">{{ warning }} <button v-if="!result" @click="init">重新加载</button></p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="busy && !result" class="empty">正在核验指标版本和数据范围…</p>
    <section v-if="mode === 'records'" class="sheet records">
      <div class="line">
        <h2>最近保存的分析路径</h2>
        <input type="search" placeholder="搜索分析名称" v-model="find" />
      </div>
      <p>打开时重新取数，不保存结果明细。权限或指标版本失效后将隐藏相关路径。</p>
      <button v-for="a in records" :key="a.id" @click="jump(a.body.steps.length - 1, a)" :disabled="busy">
        {{ a.body.title }} · {{ a.body.steps.length }} 步 ·
        {{ new Date(a.body.changed).toLocaleString('zh-CN') }}
      </button>
      <p v-if="!records.length">没有匹配的记录。可从下方分析路径保存当前步骤。</p>
    </section>
    <template v-if="!result && metrics.length && !busy">
      <p>可尝试其他已发布指标</p>
      <button v-for="m in metrics" :key="key(m)" @click="start(m)">{{ m.spec.name }}</button>
    </template>
    <fieldset v-if="report && result && library" :disabled="busy">
      <button
        class="mobile-toggle filters-toggle"
        aria-controls="analysis-conditions"
        :aria-expanded="showConditions"
        @click="showConditions = !showConditions"
      >
        <span>{{ result.metric.spec.name }} · {{ period(result.query) }}</span>
        {{ showConditions ? '收起条件' : '调整条件' }}
      </button>
      <QueryBar
        id="analysis-conditions"
        :class="{ compact: !showConditions }"
        :query="result.query"
        :fields="fields"
        :metrics="metrics"
        :info="info"
        @change="run($event)"
        @metric="switchMetric"
      />
      <div class="trace">
        <b>分析路径</b>
        <button
          v-for="(step, i) in path"
          :key="i"
          :aria-current="i === cursor ? 'step' : undefined"
          @click="jump(i)"
          :title="period(steps[i].query)"
        >
          {{
            steps[i].parent != null && steps[i].parent !== i - 1
              ? '从第' + (steps[i].parent! + 1) + '步分支 · '
              : ''
          }}{{ i + 1 }}　{{ step }}
        </button>
        <button
          v-if="steps.length > 1"
          :disabled="cursor === 0"
          @click="jump(steps[cursor].parent ?? cursor - 1)"
        >
          返回上一步
        </button>
      </div>
      <div class="brief" v-if="report.drivers.length && result.total.change !== null">
        <b>变化摘要</b>
        <span
          >{{ result.metric.spec.name }}较对比期{{ describeChange(result.total.change) }}。变化幅度最大的是{{
            label(report.drivers[0].labels)
          }}（{{ signed(report.drivers[0].change, unit) }}）。</span
        >
        <button v-if="next && report.drivers[0].labels.every(Boolean)" @click="dig(report.drivers[0].labels)">
          按{{ next.name }}继续拆解 →
        </button>
      </div>
      <div class="analysis-grid">
        <section class="sheet insight">
          <div class="line">
            <h2>
              {{ result.metric.spec.name }}
              <span> / {{ result.query.groups.map(field).join(' × ') || '合计' }}</span>
            </h2>
            <div class="display-types">
              <button
                v-for="(text, code) in options"
                :key="code"
                :aria-pressed="mode === 'chart' && chart === code"
                @click="chooseChart(code)"
              >
                {{ text }}
              </button>
              <SourceVerification :result="result" />
              <button :aria-pressed="mode === 'evidence'" @click="mode = 'evidence'">计算依据</button>
            </div>
          </div>
          <div class="score">
            <div>
              <p>{{ period(result.query) }}</p>
              <strong>{{ amount(result.total.value, unit) }}</strong>
            </div>
            <div>
              <p>
                对比期
                <template v-if="result.prior"
                  >{{ result.prior.start }} 至 {{ shift(result.prior.end, -1) }}</template
                >
              </p>
              <b>{{ amount(result.total.prior, unit) }}</b>
            </div>
            <div>
              <p>变化 · 变化率</p>
              <b :class="{ down: (result.total.change ?? 0) < 0 }"
                >{{ signed(result.total.change, unit) }} ·
                {{ result.total.growth == null ? '—' : result.total.growth.toFixed(2) + '%' }}</b
              >
            </div>
          </div>
          <template v-if="mode === 'evidence'">
            <MetricLineage
              :metric="result.metric"
              :library="library"
              :dataset="dataset(result.metric)"
              @open="switchMetric"
              @close="mode = 'chart'"
            />
            <p>
              筛选条件　{{
                Object.entries(result.query.filters)
                  .map(([k, v]) => field(k) + ' = ' + v)
                  .join('，') || '当前账号全部授权范围'
              }}
            </p>
            <p>
              指标 {{ result.query.metric }}　/　数据集 {{ result.dataset }} v{{
                result.metric.spec.version
              }}　/　{{ result.batch || '实时视图' }} · 读取于 {{ readAt }}
            </p>
          </template>
          <MetricResult v-else-if="chart === 'TABLE' || !result.rows.length" :result="result" />
          <template v-else>
            <Visual :result="result" :kind="chart" @select="dig" />
            <div class="line underneath">
              <label v-if="nextFields.length"
                >点击图形或贡献项下钻到
                <select v-model="drill" aria-label="下钻到">
                  <option v-for="f in nextFields" :key="f.key" :value="f.key">{{ f.name }}</option>
                </select>
              </label>
              <span v-else>当前没有可进一步拆分的维度</span>
              <button
                v-if="result.query.groups.length === 1 && next"
                @click="run({ ...result.query, groups: [...result.query.groups, next.key] }, 'TABLE')"
              >
                交叉查看 {{ next.name }}
              </button>
            </div>
          </template>
        </section>
        <Drivers :analysis="report" :next="next" @focus="dig" />
      </div>
      <Impact v-if="info.actions.includes('study:attribute')" :result="result" @drill="run($event,'LINE')" />
      <MetricTree v-if="result.prior && info.actions.includes('study:tree')" :result="result" :fields="fields" :metrics="metrics" @drill="run($event,'TABLE')" />
      <label class="trace" v-if="info.actions.includes('task:feedback') && steps[cursor]?.runId">
        这一步有帮助吗？
        <select
          aria-label="步骤反馈"
          :key="steps[cursor].runId"
          @change="rate(($event.target as HTMLSelectElement).value)"
        >
          <option value="">选择反馈</option>
          <option v-for="v in ['正确', '口径', '条件', '质量', '权限', '性能']" :key="v" :value="v">
            {{ v === '正确' ? '结果正确' : v + '问题' }}
          </option>
        </select>
      </label>
      <div v-if="shelf?.edit" class="sheet tools">
        <div>
          <h2>保留分析路径</h2>
          <p>最多 8 步。回到此前步骤继续分析，原分支仍可打开。{{ dirty ? '有未保存的更改。' : '' }}</p>
        </div>
        <input aria-label="分析名称" v-model="title" maxlength="64" @input="dirty = true" />
        <button v-if="book" @click="persist(false, true)">删除路径</button>
        <button v-if="book" @click="persist(true)">另存为</button>
        <button class="primary" :disabled="!title.trim()" @click="persist()">保存路径</button>
      </div>
    </fieldset>
    <PublishBoard
      v-if="publishing"
      :title="title"
      :steps="steps"
      :path="path"
      @close="publishing = false"
      @open="emit('board', $event)"
    />
  </main>
</template>

<style scoped src="./studio.css"></style>
