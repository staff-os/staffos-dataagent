<script setup lang="ts">
import { computed } from 'vue'
import type { Pool } from '../data'

const props=defineProps<{pool:Pool}>()
const emit=defineEmits<{refresh:[]}>()
const recent=computed(()=>props.pool.activity)
const labels={COMPLETE:'完成',ACQUIRE_FAILED:'未取得连接',TIMEOUT:'执行超时',REJECTED:'校验拦截',FAILED:'流程异常',
  CANCELLED:'取消',SATURATED:'队列已满'}
const suggestion=computed(()=>{
  const p=props.pool, v=recent.value
  if(p.waiting||v.saturated)return '出现连接排队。先错开定时刷新，检查是否有模型反复全量读取。'
  if(v.timeouts||v.failures)return '有异常请求。请核对视图可用性、网络和下游任务的执行记录。'
  if(v.heldP95>=5000)return '连接持有时间较长。可在模型详情检查读取行数、时间范围和关联字段。'
  return ''
})
</script>
<template>
  <details class="pool-records">
    <summary>连接运行情况 · 使用 {{pool.active}} / {{pool.capacity}} · 等待 {{pool.waiting}}</summary>
    <div class="pool-top">
      <span>空闲 {{pool.idle}} · 最多同时受理 {{pool.admissionLimit}} 次借用</span>
      <button @click="emit('refresh')">刷新运行情况</button>
    </div>
    <p v-if="suggestion" class="pool-warn">{{suggestion}}</p>
    <template v-if="recent.samples">
      <dl>
        <div><dt>取得连接</dt><dd>{{recent.borrowed}} / {{recent.samples}}</dd></div>
        <div><dt>等待 P95</dt><dd>{{recent.waitP95}} ms</dd></div>
        <div><dt>持有 P95</dt><dd>{{recent.borrowed?recent.heldP95+' ms':'—'}}</dd></div>
      </dl>
      <p>排队已满 {{recent.saturated}} · 异常 {{recent.failures}} · 超时 {{recent.timeouts}} · 取消 {{recent.cancelled}} · 校验拦截 {{recent.rejected}}</p>
      <div class="pool-list">
        <table><thead><tr><th>结束时间</th><th>结果</th><th>等待</th><th>持有</th></tr></thead>
          <tbody><tr v-for="(entry,i) in recent.recent" :key="entry.at+i" :class="{'pool-warn':entry.outcome!=='COMPLETE'}">
            <td>{{new Date(entry.at).toLocaleTimeString('zh-CN',{hour12:false})}}</td>
            <td>{{labels[entry.outcome]}}</td>
            <td>{{entry.outcome==='SATURATED'?'—':entry.acquireMillis+' ms'}}</td>
            <td>{{entry.heldMillis==null?'—':entry.heldMillis+' ms'}}</td>
          </tr></tbody>
        </table>
      </div>
    </template>
    <p v-else>当前连接池暂无使用记录。可在访问授权视图后刷新。</p>
    <p>最近 15 分钟内最多 256 次借用，展示最近 8 次。P95 表示 95% 的请求耗时不超过该值。持有时间包括其他来源等待和处理过程。更换或回收连接池会清空记录。</p>
  </details>
</template>
<style scoped>
.pool-records{margin-block:12px;background:var(--wash);border:1px solid var(--border);padding:10px 12px;border-radius:8px;font-size:13px}
summary{cursor:pointer;color:var(--accent);font-weight:600}
.pool-top{display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;margin-top:10px}
dl{display:grid;grid-template-columns:repeat(auto-fit,minmax(95px,1fr));gap:10px;margin:12px 0}
dt,p{color:var(--muted);line-height:1.65;margin:7px 0}
dd{margin:1px 0 0;font-weight:650;font-size:16px;color:var(--text)}
.pool-list{overflow:auto}
table{width:100%;min-width:330px;font-size:12px}
.pool-list th,.pool-list td{text-align:right;white-space:nowrap;padding:7px}
.pool-list :is(td,th):first-child{text-align:left}
.pool-warn,.pool-warn td{color:#99512a}
:global(.dark) .pool-records .pool-warn,:global(.dark) .pool-records .pool-warn td{color:#ffd19b}
</style>
