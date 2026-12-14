<script setup lang="ts">
import { computed } from 'vue'
import { label, signed, amount, type Analysis } from './study'
import type { Field } from '../data'
const props = defineProps<{ analysis: Analysis; next?: Field }>()
const emit = defineEmits<{ focus: [labels: (string | null)[]] }>()
const total = computed(() => props.analysis.result.total.change)
const unit = computed(() => props.analysis.result.metric.spec.unit)
const width = computed(() => Math.max(1, ...props.analysis.drivers.map((d) => Math.abs(d.change))))
const count = computed(() => props.analysis.drivers.filter((d) => d.singlePeriod).length)
</script>

<template>
  <section class="sheet driver-panel">
    <div class="line">
      <h2>变化贡献</h2>
      <span class="verified" v-if="analysis.reconciled != null">✓ 差额已对平</span>
    </div>
    <p v-if="analysis.reason" class="note">{{ analysis.reason }}</p>
    <template v-else>
      <p class="note">按变化绝对值排序。贡献率 = 分组差额 ÷ 总差额。</p>
      <div class="drivers">
        <button
          v-for="(driver, index) in analysis.drivers"
          :key="index"
          :aria-label="(next ? '下钻' : '查看') + ' ' + label(driver.labels)"
          :disabled="!next || driver.labels.some((x) => !x)"
          @click="emit('focus', driver.labels)"
        >
          <span>{{ label(driver.labels) }}{{ driver.singlePeriod ? ' *' : '' }}</span>
          <b>{{ signed(driver.change, unit) }}</b>
          <i
            ><u
              :class="{ negative: driver.change < 0 }"
              :style="{ width: (Math.abs(driver.change) / width) * 50 + '%' }"
            ></u
          ></i>
          <small>{{ driver.contribution == null ? '—' : driver.contribution.toFixed(1) + '%' }}</small>
        </button>
      </div>
      <p v-if="count">* 完整账本中 {{ count }} 组只有一期有记录，缺少的一期按零计算。</p>
      <p v-if="total === 0">总差额为零，不计算贡献率。</p>
      <p v-else-if="analysis.drivers.some((d) => d.contribution != null && d.contribution < 0)">
        负贡献表示抵消了部分总变化，因此其他组的贡献可能超过 100%。
      </p>
    </template>
    <div v-if="analysis.factors.length" class="formula">
      <h2>净额拆解</h2>
      <p>实收变化 − 退款变化 = 净额变化</p>
      <div v-for="factor in analysis.factors" :key="factor.metric">
        <span
          >{{ factor.metric === 'PAID@1' ? '实收影响' : '退款影响'
          }}<small>{{ amount(factor.prior, unit) }} → {{ amount(factor.value, unit) }}</small></span
        >
        <b>{{ signed(factor.effect, unit) }}</b>
      </div>
      <div>
        <span>合计影响</span><b>{{ signed(total, unit) }}</b>
      </div>
    </div>
  </section>
</template>
<style scoped>
.driver-panel {
  padding: 20px;
  min-width: 0;
}
.note {
  margin: 8px 0 12px;
}
.verified {
  font-size: 12px;
  color: var(--accent);
  font-weight: 600;
}
.drivers {
  max-height: 300px;
  overflow: auto;
  margin-bottom: 12px;
}
.drivers button {
  display: grid;
  align-items: center;
  grid-template-columns: minmax(0, 1fr) auto;
  width: 100%;
  gap: 5px 12px;
  text-align: left;
  padding: 10px 0;
  background: transparent;
  border: 0;
}
.drivers button:not(:disabled):hover {
  background: var(--wash);
}
.drivers button:disabled {
  opacity: 1;
}
.drivers i {
  position: relative;
  height: 7px;
  border-radius: 2px;
  background: var(--wash);
}
.drivers i:before {
  position: absolute;
  content: '';
  left: 50%;
  height: 13px;
  top: -3px;
  border-left: 1px solid #9cade0;
}
.drivers u {
  position: absolute;
  background: #278267;
  left: 50%;
  height: 100%;
  border-radius: 2px;
}
.drivers u.negative {
  background: #ce714b;
  right: 50%;
  left: auto;
}
.drivers small {
  text-align: right;
  color: var(--muted);
}
.drivers span {
  white-space: normal;
  overflow-wrap: anywhere;
}
.formula {
  border-top: 1px solid var(--border);
  margin-top: 20px;
  padding-top: 16px;
}
.formula p {
  margin: 6px 0;
}
.formula div {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  align-items: center;
  font-size: 13px;
  padding: 9px 0;
}
.formula small {
  display: block;
  color: var(--muted);
}
.formula div:last-child {
  border-top: 1px dashed var(--border);
}
</style>
