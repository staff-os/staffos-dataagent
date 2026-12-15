<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, ApiError } from '../sales'
import { amount, signed, label } from './study'
import type { Result, Query } from '../metrics'

type Effect = { name: string; amount: number }
interface Branch {
  labels: (string | null)[]
  evidence: Record<string, { prior: number; value: number }>
  effects: Effect[]
  change: number
  contribution: number | null
  frozen: number | null
  singlePeriod: boolean
}
interface Report {
  batch: string
  unit: string
  ratio: boolean
  change: number
  effects: Effect[]
  branches: Branch[]
  rounding: number
  reconciled: number
}
const props = defineProps<{ result: Result }>()
const emit = defineEmits<{ drill: [q: Query] }>()
const names: Record<string, string> = {
  'PAID@1': '实收金额',
  'PAY_COUNT@1': '收款笔数',
  'REFUND@1': '退款金额',
  'RETURN_COUNT@1': '退款笔数',
}
const order = ref('region')
const report = ref<Report>()
const busy = ref(false)
const problem = ref('')
const active = ref<Branch>()
const peak = computed(() => Math.max(1, ...(report.value?.effects.map((e) => Math.abs(e.amount)) ?? [])))
const groups = computed(() => {
  const grouped = new Map<string | null, Branch[]>()
  for (const item of report.value?.branches ?? []) {
    const k = item.labels[0]
    if (!grouped.has(k)) grouped.set(k, [])
    grouped.get(k)!.push(item)
  }
  return Array.from(grouped, ([name, rows]) => ({
    name,
    rows,
    total: rows.reduce((a, r) => a + r.change, 0),
  })).sort((a, b) => Math.abs(b.total) - Math.abs(a.total))
})
let sequence = 0
watch(
  () => props.result,
  () => {
    sequence++
    report.value = undefined
    active.value = undefined
    problem.value = ''
    busy.value = false
  },
)
async function load() {
  const id = ++sequence
  busy.value = true
  problem.value = ''
  report.value = undefined
  active.value = undefined
  try {
    const r = await api<Report>('studies/attribute', {
      query: props.result.query,
      batch: props.result.batch,
      first: order.value,
    })
    if (id !== sequence) return
    report.value = r
    active.value = r.branches[0]
  } catch (e) {
    if (id === sequence)
      problem.value =
        e instanceof ApiError && e.status === 409
          ? '数据批次或核对结果已变化，请重新运行原分析。'
          : e instanceof ApiError && e.status === 403
            ? '缺少归因或依赖指标的查看权限。'
            : '暂时无法归因，请检查两期数据和分母。'
  } finally {
    if (id === sequence) busy.value = false
  }
}
function drill() {
  if (!active.value) return
  const dimensions = order.value === 'region' ? ['region', 'channel'] : ['channel', 'region']
  const filters = { ...props.result.query.filters }
  for (const [i, x] of active.value.labels.entries()) if (x) filters[dimensions[i]] = x
  emit('drill', { ...props.result.query, groups: ['posted_day'], filters })
}
</script>
<template>
  <section
    v-if="
      result.batch &&
      result.total.change != null &&
      ['NET@2', 'PAID@1', 'REFUND@1', 'PAY_AVG@1', 'RETURN_AVG@1', 'RETURN_RATE@1'].includes(result.query.metric)
    "
    class="sheet impact"
  >
    <div class="line">
      <div>
        <h2>业务归因</h2>
        <p>从区域和渠道定位变化，再核对影响因素。</p>
      </div>
      <div class="controls">
        <select v-model="order" aria-label="归因路径" :disabled="busy" @change="load">
          <option value="region">区域 → 渠道</option>
          <option value="channel">渠道 → 区域</option>
        </select>
        <button class="primary" :disabled="busy" @click="load">
          {{ busy ? '正在核对…' : report ? '重新归因' : '拆解业务影响' }}
        </button>
      </div>
    </div>
    <p v-if="problem" role="alert">{{ problem }}</p>
    <template v-if="report">
      <div class="summary">
        <b>合计变化 {{ signed(report.change, report.unit) }}</b
        ><span>已对平 · {{ report.batch }}</span>
      </div>
      <p v-if="report.ratio">按整体分母拆分分子和分母的影响。各分组自身的比率不能直接相加。</p>
      <p v-else>
        各组先分解为笔数和笔均变化。缺少一侧笔均时单列新增或退出。{{
          result.query.metric === 'NET@2' ? '退款按对净额的影响反向计入。' : ''
        }}
      </p>
      <div class="effects">
        <div v-for="e in report.effects" :key="e.name" class="factor">
          <span>{{ e.name }}</span>
          <div class="rail">
            <i :class="{ neg: e.amount < 0 }" :style="{ width: (Math.abs(e.amount) / peak) * 50 + '%' }"></i>
          </div>
          <b>{{ signed(e.amount, report.unit) }}</b>
        </div>
      </div>
      <p v-if="report.rounding">显示精度调整 {{ report.rounding.toPrecision(4) }} {{ report.unit }}</p>
      <div class="impact-columns">
        <div class="tree">
          <details v-for="g in groups" :key="g.name ?? ''" open>
            <summary>
              {{ g.name ?? '空值' }} <strong>{{ signed(g.total, report.unit) }}</strong>
            </summary>
            <button
              v-for="r in g.rows"
              :key="JSON.stringify(r.labels)"
              :aria-pressed="active === r"
              @click="active = r"
            >
              <span>{{ r.labels[1] ?? '空值' }}{{ r.singlePeriod ? ' · 单期' : '' }}</span>
              <span>{{ signed(r.change, report.unit) }} · {{ amount(r.contribution, '%') }}</span>
            </button>
          </details>
        </div>
        <div class="evidence" v-if="active">
          <h3>{{ label(active.labels) }} · {{ signed(active.change, report.unit) }}</h3>
          <table>
            <thead>
              <tr>
                <th>计算依据</th>
                <th>对比期</th>
                <th>本期</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(p, k) in active.evidence" :key="k">
                <td>{{ names[k] }}</td>
                <td>{{ amount(p.prior, k.includes('COUNT') ? '笔' : '分') }}</td>
                <td>{{ amount(p.value, k.includes('COUNT') ? '笔' : '分') }}</td>
              </tr>
            </tbody>
          </table>
          <div class="line item" v-for="e in active.effects" :key="e.name">
            <span>{{ e.name }}</span
            ><b>{{ signed(e.amount, report.unit) }}</b>
          </div>
          <p>
            仅将这一组替换为对比期数据，其他组保持本期值，整体{{ result.metric.spec.name }}将为
            <b>{{ amount(active.frozen, result.metric.spec.unit) }}</b
            >。
          </p>
          <button :disabled="active.labels.some((x) => !x)" @click="drill">查看该组每日变化</button>
        </div>
      </div>
      <details class="method">
        <summary>计算方法与限制</summary>
        <p>
          两期数据来自同一完整入账批次。按绝对影响排序，贡献率为分组影响除以整体变化。总变化为零时不计算贡献率。单期缺组按零计。
        </p>
        <p>
          {{
            report.ratio
              ? '分子影响 = 组内分子差 × 两期总体分母倒数的均值。分母影响 = 组内分母差 × 两期总体分子均值的负值 ÷ 两期总体分母乘积。百分比指标的影响以百分点表示。'
              : '笔数影响 = 笔数差 × 两期笔均的均值。笔均影响 = 该组金额差 − 笔数影响。两种替换顺序各占一半。'
          }}
        </p>
        <p>
          替换模拟使用原始金额和笔数重算，分母为零时显示空值。分解解释的是算术变化，不能证明活动或政策造成了变化。
        </p>
      </details>
    </template>
  </section>
</template>
<style scoped>
.impact {
  padding: 20px;
  min-width: 0;
}
.impact p {
  font-size: 13px;
  color: var(--muted);
  line-height: 1.7;
  margin: 6px 0 12px;
}
.line,
.summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.summary {
  border-top: 1px solid var(--border);
  padding-top: 16px;
  margin-top: 12px;
}
.summary b {
  font-size: 20px;
}
.summary span {
  color: var(--accent);
  font-size: 12px;
  overflow-wrap: anywhere;
}
.effects {
  display: grid;
  gap: 10px;
  margin: 14px 0 22px;
}
.factor {
  display: grid;
  grid-template-columns: 86px minmax(50px, 1fr) minmax(125px, auto);
  gap: 10px;
  align-items: center;
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}
.factor b {
  text-align: right;
}
.rail {
  position: relative;
  background: var(--wash);
  height: 10px;
  border-radius: 4px;
}
.rail:after {
  content: '';
  position: absolute;
  left: 50%;
  height: 16px;
  top: -3px;
  border-left: 1px solid #91aaa1;
}
.rail i {
  position: absolute;
  left: 50%;
  height: 100%;
  background: #22826b;
  border-radius: 2px;
}
.rail i.neg {
  left: auto;
  right: 50%;
  background: #ca6d49;
}
.impact-columns {
  display: grid;
  grid-template-columns: minmax(250px, 2fr) minmax(300px, 3fr);
  gap: 18px;
  align-items: start;
}
.tree {
  max-height: 400px;
  overflow: auto;
}
summary {
  cursor: pointer;
  padding: 10px 0;
  font-size: 14px;
}
.tree strong {
  margin:0;
  font-size:15px;
  line-height:1.45;
  float: right;
}
.tree button {
  display: flex;
  justify-content: space-between;
  flex-wrap: wrap;
  width: 100%;
  gap: 6px;
  border: 0;
  font-size: 13px;
  background: transparent;
  padding: 10px 12px 10px 24px;
}
.tree button[aria-pressed='true'] {
  background: var(--wash);
  color: var(--accent);
  font-weight: 650;
}
.evidence {
  padding: 16px;
  border: 1px solid var(--border);
  border-radius: 10px;
  min-width: 0;
  overflow: auto;
}
.evidence h3 {
  margin: 0 0 10px;
}
.evidence table {
  width: 100%;
  min-width: 0;
  font-size: 13px;
  margin-bottom: 14px;
}
.evidence td,
.evidence th {
  text-align: right;
  padding: 8px 4px;
}
.evidence td:first-child,
.evidence th:first-child {
  text-align: left;
}
.item {
  font-size: 13px;
  margin: 6px 0;
}
.method {
  margin-top: 12px;
  border-top: 1px solid var(--border);
}
@media (max-width: 850px) {
  .impact-columns {
    grid-template-columns: 1fr;
  }
  .impact {
    padding: 14px;
  }
  .factor {
    grid-template-columns: 70px 1fr auto;
    gap: 4px;
  }
  .factor b {
    max-width: 132px;
    overflow-wrap: anywhere;
  }
}
</style>
