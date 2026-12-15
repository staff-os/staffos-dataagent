<script setup lang="ts">
import { label, type Difference } from './policy'
defineProps<{ difference: Difference }>()
</script>

<template>
  <section class="changes" aria-label="授权差异">
    <p class="state">访问状态　{{ difference.wasEnabled == null ? '未配置' : difference.wasEnabled ? '启用' : '停用' }} → {{ difference.enabled ? '启用' : '停用' }}</p>
    <template v-if="difference.changes.length">
      <div class="row heading" aria-hidden="true"><span>变更项</span><span>增加</span><span>移除</span></div>
      <div class="row" v-for="change in difference.changes" :key="change.ref ?? change.category">
        <div><b>{{change.label}}</b><small v-if="change.kept">另有 {{change.kept}} 项不变</small></div>
        <div class="added">
          <span class="mobile">增加</span>
          <span v-for="v of change.added" :key="v">{{label(change.category,v)}}</span>
          <span v-if="!change.added.length" class="zero">—</span>
        </div>
        <div class="removed">
          <span class="mobile">移除</span>
          <span v-for="v of change.removed" :key="v">{{label(change.category,v)}}</span>
          <span v-if="!change.removed.length" class="zero">—</span>
        </div>
      </div>
    </template>
    <p v-else>区域、渠道、周报和模型范围没有变化。</p>
  </section>
</template>

<style scoped>
.changes {font-size:14px;overflow-wrap:anywhere}
.state {margin:.75rem 0;color:#344c5d}
.row {display:grid;grid-template-columns:1.1fr 1fr 1fr;gap:.7rem;padding:.65rem .8rem;border-bottom:1px solid #e2e8eb}
.row > div {min-width:0}
.row small {display:block;font-size:12px;color:#637581}
.heading {background:#f2f6f8;color:#465865;font-size:13px}
.added,.removed {display:flex;gap:4px;flex-wrap:wrap;align-content:start}
.added {color:#116049}
.removed {color:#9b392c}
.added span,.removed span {background:#e5f4ee;border-radius:4px;padding:2px 7px;font-size:13px;max-width:100%}
.removed span {background:#fff0ec}
.row .zero,.row .mobile {color:#6a7883;background:none}
.mobile {display:none}
@media(max-width:610px){
  .heading {display:none}
  .row {grid-template-columns:minmax(0,1fr);gap:.4rem;padding:.65rem 0}
  .mobile {display:inline}
}
</style>
