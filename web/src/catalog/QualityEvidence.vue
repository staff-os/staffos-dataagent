<script setup lang="ts">
import type { Definition } from '../data'
import type { Evidence } from './quality'

const props=defineProps<{report:Evidence;model?:Definition;trial?:boolean}>()
const name=(key:string)=>props.model?.fields.find(f=>f.key===key)?.name??key
</script>
<template>
  <details v-if="report.checks.length||trial" :open="trial||!report.passed" class="quality-evidence">
    <summary>
      <span :class="{bad:!report.passed}">{{trial?'全量试跑':'质量检查'}} · {{report.passed?'通过':'未通过'}}</span>
      · {{report.candidate.rows.toLocaleString()}} 行 · {{report.checks.length}} 项
    </summary>
    <p v-if="report.previous?.batch">对比基线 · {{report.previous.batch}}</p>
    <div class="scroll" v-if="report.checks.length">
      <table>
        <thead><tr><th>检查项</th><th>要求</th><th>实测</th><th>结果</th></tr></thead>
        <tbody><tr v-for="(c,i) in report.checks" :key="i" :class="{bad:!c.passed}">
          <td>{{c.rule}}<small>{{c.fields.map(name).join('、')}}</small></td>
          <td>{{c.expected}}</td><td>{{c.actual}}</td>
          <td>{{c.initial?(trial||!report.passed?'待建基线':'已建基线'):c.passed?'通过':'拦截'}}</td>
        </tr></tbody>
      </table>
    </div>
    <p v-else>未配置质量规则，仅统计候选行数。</p>
    <p v-if="trial">本次按完整来源试跑，不会保存规则或替换快照。增量刷新会另行检查拼接后的结果。</p>
  </details>
</template>
<style scoped>
.quality-evidence{background:var(--paper);border:1px solid var(--border);border-radius:6px;padding:12px 14px;margin:10px 0;font-size:13px}
summary{cursor:pointer;color:var(--accent);font-weight:600}
p{margin:8px 0;color:var(--muted);line-height:1.6}
.scroll{overflow:auto;margin-top:10px}
table{width:100%;min-width:520px;table-layout:fixed;font-variant-numeric:tabular-nums}
table td,table th{padding:9px;text-align:left;overflow-wrap:anywhere;white-space:normal}
th:last-child{width:86px}
small{display:block;font-size:12px}
.bad,.bad td{color:#9b391c}
.bad td{background:#fff5ee}
:global(.dark) .quality-evidence .bad,:global(.dark) .quality-evidence .bad td{color:#ffcfb5;background:#4b3125}
</style>
