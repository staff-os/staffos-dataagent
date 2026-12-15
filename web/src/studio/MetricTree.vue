<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, ApiError } from '../sales'
import { key, ops, fmt, type Result, type Query, type Release, type Op } from '../metrics'
import { amount, signed } from './study'
interface Node {
  metric: string
  name: string
  unit: string
  op: Op
  labels: (string | null)[]
  value: number | null
  prior: number | null
  effect: number | null
  share: number | null
  residual: number | null
  note: string
  children: Node[]
}
interface Report {
  root: Node
  unit: string
  batch: string | null
}
interface Row {
  node: Node
  path: string
  level: number
}
const props = defineProps<{
  result: Result
  fields: { key: string; name: string; role: string }[]
  metrics: Release[]
}>()
const emit = defineEmits<{ drill: [q: Query] }>()
const dims = computed(() =>
  props.fields.filter((f) => f.role === 'DIMENSION' && !(f.key in props.result.query.filters)),
)
const first = ref(''),
  second = ref(''),
  filter = ref(''),
  error = ref('')
const groups = ref<string[]>([])
const open = ref(false),
  busy = ref(false)
const report = ref<Report>()
const depth = ref(2),
  toggled = ref(new Set<string>())
const names = computed(() => groups.value.map((g) => dims.value.find((f) => f.key === g)?.name).join(' → '))
const title = (n: Node) => (n.labels.length ? (n.labels[n.labels.length - 1] ?? '空值') : n.name)
const expanded = (path: string, level: number) => level < depth.value !== toggled.value.has(path)
function toggle(path: string) {
  if (!toggled.value.delete(path)) toggled.value.add(path)
}
function setDepth(n: number) {
  depth.value = n
  toggled.value.clear()
  filter.value = ''
}
const limit = ref(100)
const rows = computed(() => {
  const needle = filter.value.trim().toLowerCase()
  function visit(node: Node, path: string, level: number): Row[] {
    const next =
      needle || expanded(path, level) ? node.children.flatMap((c, i) => visit(c, path + '.' + i, level + 1)) : []
    if (
      needle &&
      !next.length &&
      ![title(node), node.metric, ...node.labels].join(' ').toLowerCase().includes(needle)
    )
      return []
    return [{ node, path, level }, ...next]
  }
  return report.value ? visit(report.value.root, '0', 0) : []
})
const peak = computed(() => rows.value.reduce((max, r) => Math.max(max, Math.abs(r.node.effect ?? 0)), 0.000001))
const active = computed(() => new Set(props.metrics.map(key)))
let attempt = 0
watch(
  () => props.result,
  () => {
    attempt++
    open.value = busy.value = false
    report.value = undefined
    error.value = ''
    const selected = props.result.query.groups.filter((k) => dims.value.some((f) => f.key === k))
    first.value = selected[0] ?? dims.value[0]?.key ?? ''
    second.value = selected[1] ?? ''
  },
  { immediate: true },
)
function reveal() {
  open.value = !open.value
  if (open.value && !report.value) calculate()
}
async function calculate() {
  const id = ++attempt
  busy.value = true
  error.value = ''
  report.value = undefined
  setDepth(2)
  limit.value = 100
  groups.value = [first.value, second.value].filter(Boolean)
  try {
    const r = await api<Report>('studies/tree', {
      query: { ...props.result.query, groups: groups.value },
      batch: props.result.batch,
    })
    if (id !== attempt) return
    if (r.root.prior !== props.result.total.prior || r.root.value !== props.result.total.value) {
      error.value = '两期合计已经变化，请重新应用分析条件。'
      return
    }
    report.value = r
  } catch (e) {
    if (id === attempt)
      error.value =
        e instanceof ApiError && e.status === 409
          ? '数据批次已变，请重新查询。'
          : e instanceof ApiError && e.status === 403
            ? '指标版本或权限已变化，请刷新。'
            : '无法计算，请减少拆分维度或缩小筛选范围。'
  } finally {
    if (id === attempt) busy.value = false
  }
}
function drill(n: Node) {
  const filters = { ...props.result.query.filters }
  n.labels.forEach((v, i) => {
    if (v != null) filters[groups.value[i]] = v
  })
  emit('drill', { ...props.result.query, metric: n.metric, groups: groups.value.slice(n.labels.length), filters })
}
</script>
<template>
  <section class="metric-tree">
    <div class="controls">
      <button @click="reveal" :aria-expanded="open">{{ open ? '收起指标树' : '展开指标树' }}</button>
      <span>沿已发布公式追溯到业务维度</span>
    </div>
    <template v-if="open">
      <form class="controls" @submit.prevent="calculate">
        <label
          >第一层业务维度<select v-model="first" :disabled="busy" @change="second = ''">
            <option value="">仅公式</option>
            <option v-for="f in dims" :key="f.key" :value="f.key">{{ f.name }}</option>
          </select></label
        >
        <label
          >第二层业务维度<select v-model="second" :disabled="!first || busy">
            <option value="">不拆分</option>
            <option v-for="f in dims.filter((f) => f.key !== first)" :key="f.key" :value="f.key">
              {{ f.name }}
            </option>
          </select></label
        >
        <button class="primary" :disabled="busy">{{ busy ? '计算中…' : '计算贡献' }}</button>
      </form>
      <p v-if="error" role="alert">{{ error }}</p>
      <template v-if="report">
        <div class="headline">
          <div>
            <b>{{ report.root.name }} · {{ signed(report.root.effect, report.unit) }}</b
            ><small>{{ names || '仅公式' }} · {{ report.batch || '实时查询' }}</small>
          </div>
          <div class="controls">
            <input type="search" v-model="filter" aria-label="检索树节点" placeholder="查指标或维度值" />
            <button @click="setDepth(1)">只看直接因素</button><button @click="setDepth(12)">展开全部</button>
          </div>
        </div>
        <div class="scroll">
          <table>
            <thead>
              <tr>
                <th>指标与分组</th>
                <th>对比期</th>
                <th>本期</th>
                <th>对根指标的影响</th>
                <th>贡献率</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="{ node: n, path, level } in rows.slice(0, limit)" :key="path" :class="{ root: !level }">
                <td :style="{ paddingLeft: 8 + level * 18 + 'px' }">
                  <button
                    v-if="n.children.length && !filter"
                    class="fold"
                    @click="toggle(path)"
                    :aria-expanded="expanded(path, level)"
                    :aria-label="'切换 ' + title(n)"
                  >
                    {{ expanded(path, level) ? '−' : '+' }}
                  </button>
                  <span v-else class="leaf">└</span>
                  <b>{{ title(n) }}</b>
                  <small v-if="!n.labels.length">{{ ops[n.op] }} · v{{ n.metric.split('@').pop() }}</small>
                  <small v-if="n.note">{{ n.note }}</small>
                  <small v-if="n.residual">分解余差 {{ signed(n.residual, report.unit) }}</small>
                </td>
                <td>{{ amount(n.prior, n.unit) }}</td>
                <td>{{ amount(n.value, n.unit) }}</td>
                <td>
                  <strong>{{ signed(n.effect, report.unit) }}</strong>
                  <div
                    v-if="n.effect"
                    class="bar"
                    :class="{ negative: n.effect < 0 }"
                    :style="{ width: (Math.abs(n.effect) / peak) * 100 + '%' }"
                  ></div>
                </td>
                <td>{{ fmt(n.share, '%') }}</td>
                <td>
                  <button
                    v-if="
                      level &&
                      active.has(n.metric) &&
                      !n.labels.includes(null) &&
                      Object.keys(result.query.filters).length + n.labels.length <= 8
                    "
                    @click="drill(n)"
                  >
                    分析此项
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <button v-if="limit < rows.length" @click="limit += 100">
          继续显示（剩余 {{ rows.length - limit }}）
        </button>
        <p v-if="!rows.length">没有匹配的节点。</p>
        <p>
          各行影响以根指标为单位。同一父项下的贡献与余差相加等于父项影响，请勿跨层累加。乘除法取两种替换顺序的平均。根指标变化为零时不计算贡献率。
        </p>
      </template>
    </template>
  </section>
</template>
<style scoped>
.metric-tree {
  background: var(--paper);
  margin: 14px 0;
  padding: 16px;
  border: 1px solid var(--border);
  border-radius: 12px;
  min-width: 0;
}
.controls,
.headline,
label {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.headline {
  justify-content: space-between;
  margin: 18px 0 10px;
}
form {
  margin-top: 12px;
}
small,
p,
.controls span {
  color: var(--muted);
  font-size: 13px;
}
small {
  display: block;
  margin: 4px 0 0 25px;
  max-width: 34ch;
  overflow-wrap: anywhere;
}
.headline small {
  margin-left: 0;
  max-width: 55ch;
}
.scroll {
  overflow: auto;
  max-height: 540px;
}
table {
  border-collapse: collapse;
  min-width: 800px;
  width: 100%;
  font-variant-numeric: tabular-nums;
}
td,
th {
  text-align: right;
  padding: 10px 8px;
  border-bottom: 1px solid var(--border);
  white-space: nowrap;
}
td:first-child,
th:first-child {
  text-align: left;
  white-space: normal;
  min-width: 176px;
}
th {
  position: sticky;
  top: 0;
  z-index: 1;
  background: var(--wash);
}
.root {
  background: var(--active);
}
.metric-tree td strong {
  font-size: 15px;
  line-height: 1.3;
  color: var(--text);
}
.metric-tree p {
  margin: 14px 0 0;
  line-height: 1.6;
}
.metric-tree tr:hover {
  background: var(--wash);
}
.metric-tree td:last-child button {
  font-size: 13px;
  padding: 4px 8px;
  min-height: 28px;
}
.bar {
  height: 4px;
  background: var(--accent);
  margin: 4px 0 0 auto;
  border-radius: 2px;
}
.negative {
  background: #d1793c;
}
.fold,
.leaf {
  display: inline-grid;
  place-items: center;
  min-width: 21px;
  width: 21px;
  height: 21px;
  min-height: 0;
  padding: 0;
  margin-right: 4px;
  color: var(--muted);
}
</style>
