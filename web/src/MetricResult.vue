<script setup lang="ts">
import { fmt, type Result } from './metrics'
defineProps<{result:Result}>()
</script>

<template>
  <div class="sheet table">
    <table>
      <thead><tr><th>分组</th><th>本期（{{ result.metric.spec.unit }}）</th><th>对比期</th><th>变化</th><th>变化率</th><th>占比</th><th>排名</th></tr></thead>
      <tbody><tr v-for="(row,i) in [result.total,...result.rows]" :key="i">
        <td>{{ i ? row.labels.map(v=>v ?? '空值').join(' / ') : '合计' }}</td>
        <td>{{ fmt(row.value) }}</td><td>{{ fmt(row.prior) }}</td><td>{{ fmt(row.change) }}</td>
        <td>{{ fmt(row.growth,'%') }}</td><td>{{ fmt(row.share,'%') }}</td><td>{{ row.rank ?? '—' }}</td>
      </tr></tbody>
    </table>
  </div>
  <p class="foot">{{ result.metric.spec.name }} v{{ result.metric.version }} · {{ result.dataset }} v{{ result.metric.spec.version }}
    · {{ result.batch || '实时视图' }}
    <template v-if="result.prior"> · 对比区间 [{{ result.prior.start }}, {{ result.prior.end }})</template>
    · 无记录、分母为零或不适用时显示 —</p>
  <p class="foot" v-if="result.policy">{{result.policy.aggregation}} {{result.policy.missing}}</p>
</template>
