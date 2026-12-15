<script setup lang="ts">
import { computed, ref } from 'vue'
import type { ConnectionDetail } from '../data'

const props = defineProps<{ monitor: ConnectionDetail['monitor'] }>()
const emit = defineEmits<{ change: [action: string, minutes?: number] }>()
const plan = computed(() => props.monitor.watch.body)
const minutes = ref(plan.value.minutes)
const options = [[0, '手动'], [15, '每 15 分钟'], [60, '每小时'], [360, '每 6 小时'], [1440, '每 24 小时']] as const
const stamp = (value: string) => new Date(value).toLocaleString('zh-CN', { hour12: false })
</script>

<template>
  <section class="source-monitor" aria-label="元数据同步">
    <header>
      <b>元数据同步</b>
      <button @click="emit('change','diagnose')">立即同步</button>
    </header>
    <p v-if="monitor.pool">
      只读连接池　使用 {{ monitor.pool.active }} / {{ monitor.pool.capacity }}　空闲 {{ monitor.pool.idle }}　等待 {{ monitor.pool.waiting }}
    </p>
    <p v-if="plan.synced">上次成功 {{ stamp(plan.synced) }} · {{ Object.keys(plan.latest).length }} 个字段</p>
    <p v-else>首次成功同步后，将以当前字段作为比较基准。</p>
    <div class="schedule">
      <label>自动巡检
        <select v-model="minutes">
          <option v-for="[value, label] in options" :key="value" :value="value">{{ label }}</option>
        </select>
      </label>
      <button @click="emit('change','watch',minutes)" :disabled="minutes === plan.minutes">保存计划</button>
    </div>
    <p v-if="plan.next">下次巡检 {{ stamp(plan.next) }} · 修改连接后需重新启用</p>
    <p v-if="plan.failures" class="warn">连续失败 {{ plan.failures }} 次，已保留上次成功结果。请查看检查记录。</p>
    <div v-if="plan.changes.length">
      <b class="warn">发现 {{ plan.changes.length }} 项变化</b>
      <p v-for="c in plan.changes" :key="c.column">
        {{ !c.before ? '新增' : !c.after ? '移除' : '类型变更' }} · {{ c.column }}　{{ c.before || '—' }} → {{ c.after || '—' }}
      </p>
      <p>确认只会更新比较基准。请先核对下游模型，已发布版本不会自动变更。</p>
      <button :disabled="!!plan.failures" @click="emit('change','acceptSchema')">确认字段变化</button>
    </div>
    <details v-if="plan.synced">
      <summary>查看同步清单</summary>
      <div v-for="(type, column) in plan.latest" :key="column"><code>{{ column }}</code> · {{ type }}</div>
    </details>
  </section>
</template>

<style scoped>
.source-monitor { border-block: 1px solid #dce5e5; padding: 14px 0; font-size: 13px; overflow-wrap:anywhere }
header,.schedule,label { display:flex; flex-wrap:wrap; gap:10px; align-items:center }
header { justify-content:space-between }
.source-monitor p { margin:8px 0; color:#506779 }
.source-monitor .warn { color:#a44312 }
details { margin-top:12px; line-height:1.9 }
summary { color:#086855; cursor:pointer }
select { width:auto }
</style>
