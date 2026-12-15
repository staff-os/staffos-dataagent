<script setup lang="ts">
import { ref, onBeforeUnmount } from 'vue'
import { api, ApiError } from '../sales'
const props = defineProps<{ id: string; version: number }>()
type State = {
  batch: string | null
  rows: number
  expires: string | null
  bytes: number
  buildMillis: number
  summaryRows:number|null; indexes: string[]
}
const state = ref<State>(),
  pending = ref(''),
  problem = ref('')
const now = ref(Date.now())
const tick = setInterval(() => (now.value = Date.now()), 10000)
onBeforeUnmount(() => clearInterval(tick))
async function execute(action: string) {
  if (pending.value) return
  pending.value = action
  problem.value = ''
  try {
    state.value = await api<State>('data/accelerate', { ...props, action })
    now.value = Date.now()
  } catch (e) {
    problem.value =
      e instanceof ApiError && e.status === 429
        ? '另一个快照正在构建，请稍后再试。'
        : '操作未完成，请重新检查快照状态、权限或源表。'
    state.value = undefined
  } finally {
    pending.value = ''
  }
}
execute('status')
</script>
<template>
  <section class="acceleration" :aria-busy="!!pending">
    <div class="line">
      <h2>物化加速</h2>
      <div class="controls">
        <button :disabled="!!pending" @click="execute('status')">检查状态</button>
        <button v-if="state?.batch" :disabled="!!pending" @click="execute('clear')">清除快照</button>
        <button class="primary" :disabled="!!pending" @click="execute('refresh')">
          {{ pending === 'refresh' ? '正在构建…' : state?.batch ? '刷新快照' : '构建快照' }}
        </button>
      </div>
    </div>
    <p v-if="problem" role="alert">{{ problem }}</p>
    <template v-else-if="state">
      <b v-if="state.batch && state.expires && Date.parse(state.expires) > now"
        >指标查询使用本人快照 · {{ new Date(state.expires).toLocaleString() }} 到期</b
      >
      <b v-else>指标查询直接读取源表</b>
      <p v-if="state.batch">
        {{ state.rows.toLocaleString() }} 行 · {{state.summaryRows==null?"明细模式":state.summaryRows+" 组预汇总"}} · {{ (state.bytes / 1048576).toFixed(2) }} MiB · 构建
        {{ state.buildMillis }} ms · 索引 {{ state.indexes.join('、') || '无' }}
      </p>
    </template>
    <p>有效期一小时。来源数据发生变化后请主动刷新，过期自动直查。字段检查和预览始终读取源表。</p>
  </section>
</template>
<style scoped>
.acceleration {
  padding: 16px;
  margin-block: 18px;
  background: var(--wash);
  border-radius: 12px;
}
.acceleration p {
  font-size: 13px;
  margin: 8px 0 0;
  overflow-wrap: anywhere;
}
.line {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
</style>
