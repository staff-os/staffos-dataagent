<script setup lang="ts">
import { computed, inject, ref, watch, type ComputedRef } from 'vue'
import { api, ApiError } from './sales'
import { fmt, ops, type Result, type Item, type Op } from './metrics'
interface Proof {
  key: string
  name: string
  op: Op
  meaning: string
  unit: string
  field?: string
  left?: string
  right?: string
}
interface Verification {
  result: Result
  lineage: Proof[]
  names: Record<string, string>
  checkedAt: string
}
const props = defineProps<{ result: Result }>()
const enabled = inject<ComputedRef<boolean>>('canVerify')
const panel = ref<HTMLDialogElement>()
const proof = ref<Verification>()
const error = ref(''),
  busy = ref(false),
  onlyChanges = ref(false)
let sequence = 0
function clear() {
  sequence++
  busy.value = false
  error.value = ''
  proof.value = undefined
  onlyChanges.value = false
}
watch(
  () => props.result,
  () => {
    panel.value?.close()
    clear()
  },
)
async function check() {
  if (busy.value) return
  clear()
  const request = sequence
  busy.value = true
  if (!panel.value?.open) panel.value?.showModal()
  try {
    const result = await api<Verification>('explore/verify', props.result.query)
    if (request === sequence) proof.value = result
  } catch (e) {
    if (sequence !== request) return
    const code = e instanceof ApiError ? e.status : 0
    error.value =
      code === 403 || code === 401
        ? '当前访问范围或指标版本已变化，无法继续核对。'
        : code === 409
          ? '数据批次发生变化，请重新打开分析。'
          : '暂时无法核对，请检查来源或减小分组范围。'
  } finally {
    if (request === sequence) busy.value = false
  }
}
const query = computed(() => props.result.query)
const unit = computed(() => props.result.metric.spec.unit)
function label(key: string) {
  return proof.value?.names[key] ?? key
}
function operand(key?: string) {
  return proof.value?.lineage.find((n) => n.key === key)?.name ?? key
}
const rows = computed(() => {
  if (!proof.value) return []
  const latest = proof.value.result
  const oldRows = new Map(props.result.rows.map((r) => [JSON.stringify(r.labels), r]))
  const newRows = new Map(latest.rows.map((r) => [JSON.stringify(r.labels), r]))
  function pair(name: string, a?: Item, b?: Item) {
    const delta = a?.value != null && b?.value != null ? b.value - a.value : null
    const status = !a
      ? '新增组'
      : !b
        ? '缺少组'
        : a.value !== b.value
          ? '本期变化'
          : a.prior !== b.prior
            ? '对比期变化'
            : '一致'
    return { name, a, b, status, delta }
  }
  return [
    pair('合计', props.result.total, latest.total),
    ...Array.from(new Set([...oldRows.keys(), ...newRows.keys()]), (id) => {
      const a = oldRows.get(id),
        b = newRows.get(id)
      return pair((a ?? b)!.labels.map((s) => s ?? '空值').join(' / '), a, b)
    }),
  ]
})
const changed = computed(() => rows.value.filter((r) => r.status !== '一致'))
const showPrior = computed(() => !!props.result.prior)
</script>
<template>
  <button v-if="enabled" type="button" class="verify-open" @click="check">核对源数据</button>
  <Teleport to="body">
    <dialog ref="panel" v-if="enabled" class="verify" aria-label="核对源数据" @close="clear">
      <div class="line">
        <h2>{{ result.metric.spec.name }} · 来源核对</h2>
        <button type="button" @click="panel?.close()">关闭核对</button>
      </div>
      <p v-if="busy" role="status">正在按当前权限重算，跳过结果缓存和物化快照…</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <template v-if="proof">
        <div class="verdict" role="status">
          <b>{{ changed.length ? '发现 ' + changed.length + ' 项差异' : '合计与分组一致' }}</b>
          <span>核对时间 {{ new Date(proof.checkedAt).toLocaleString('zh-CN') }}</span>
        </div>
        <p>页面取数 · {{ result.batch || '实时视图' }}　来源重算 · {{ proof.result.batch || '实时视图' }}</p>
        <p v-if="result.batch !== proof.result.batch">
          两次取数的批次或来源不同。请结合刷新时间和权限变化判断差异。
        </p>
        <p>
          {{ result.dataset }} v{{ result.metric.spec.version }} · {{ result.metric.spec.name }} v{{
            result.metric.version
          }}
          · {{ query.groups.map(label).join(' / ') || '不分组' }}
        </p>
        <p v-if="query.time">
          {{ label(query.time) }} · {{ query.start }} 至 {{ query.end }}（不含）<template v-if="result.prior"
            >　对比 {{ result.prior.start }} 至 {{ result.prior.end }}（不含）</template
          >
        </p>
        <p v-if="Object.keys(query.filters).length">
          筛选 ·
          {{
            Object.entries(query.filters)
              .map(([k, v]) => label(k) + ' = ' + v)
              .join('，')
          }}
        </p>
        <label v-if="changed.length"><input type="checkbox" v-model="onlyChanges" /> 仅看差异</label>
        <div class="scroll">
          <table>
            <thead>
              <tr>
                <th>分组</th>
                <th>页面值</th>
                <th>源数据</th>
                <th>本期差额</th>
                <template v-if="showPrior"
                  ><th>页面对比期</th>
                  <th>来源对比期</th></template
                >
                <th>状态</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, i) in onlyChanges ? changed : rows" :key="i">
                <td>{{ row.name }}</td>
                <td>{{ fmt(row.a?.value ?? null, unit) }}</td>
                <td>{{ fmt(row.b?.value ?? null, unit) }}</td>
                <td>{{ fmt(row.delta, unit === '%' ? ' 个百分点' : unit) }}</td>
                <template v-if="showPrior"
                  ><td>{{ fmt(row.a?.prior ?? null, unit) }}</td>
                  <td>{{ fmt(row.b?.prior ?? null, unit) }}</td></template
                >
                <td>{{ row.status }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <p>差额按来源减页面计算，缺失值保留为空。重算不更新当前页面或已有快照。</p>
        <details open>
          <summary>指标口径与依赖 · {{ proof.lineage.length }} 项</summary>
          <div class="rule" v-for="n in proof.lineage" :key="n.key">
            <b>{{ n.name }} v{{ n.key.split('@').pop() }}</b>
            <span
              >{{ n.left ? operand(n.left) : n.field }} · {{ ops[n.op] }} {{ operand(n.right) }} ·
              {{ n.unit }}</span
            >
            <small>{{ n.meaning }}</small>
          </div>
        </details>
      </template>
      <button v-if="!busy" type="button" @click="check">重新核对</button>
    </dialog>
  </Teleport>
</template>
<style scoped>
.verify {
  max-width: min(94vw, 960px);
  width: 94vw;
  max-height: 88dvh;
  overflow: auto;
  min-width: 0;
  border: 1px solid var(--border);
  border-radius: 14px;
  color: var(--text);
  background: var(--paper);
  padding: clamp(14px, 3vw, 24px);
  font-size: 14px;
}
.verify::backdrop {
  background: rgb(10 27 48/0.32);
}
.line,
.verdict {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.verify h2 {
  font-size: 18px;
  margin: 0;
}
.verdict {
  padding: 12px;
  background: var(--wash);
  margin: 16px 0 12px;
  border-radius: 8px;
}
.verdict b {
  color: var(--accent);
}
p,
small,
.verdict span {
  font-size: 13px;
  color: var(--muted);
  overflow-wrap: anywhere;
}
p {
  margin: 8px 0;
}
.scroll {
  overflow: auto;
  max-height: 36dvh;
}
table {
  width: 100%;
  margin: 8px 0;
  font-size: 13px;
  border-collapse: collapse;
}
td,
th {
  text-align: right;
  padding: 10px;
  white-space: nowrap;
  border-bottom: 1px solid var(--border);
}
th {
  position: sticky;
  top: 0;
  background: var(--wash);
}
td:first-child,
th:first-child {
  text-align: left;
}
details {
  margin: 16px 0;
}
summary {
  cursor: pointer;
  font-weight: 600;
}
.rule {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(190px, 100%), 1fr));
  gap: 6px;
  margin: 8px 0;
  padding: 10px 0;
  border-bottom: 1px solid var(--border);
  overflow-wrap: anywhere;
}
.verify-open {
  font-size: 13px;
}
@media print {
  .verify-open,
  .verify {
    display: none;
  }
}
</style>
