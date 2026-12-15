<script setup lang="ts">
import { onBeforeUnmount, ref, computed } from 'vue'
import { api, ApiError } from './sales'

interface Model {
  name: string
  prompt: string
}
interface Event {
  user: number
  category: string
  operation: string
  outcome: string
  elapsed: number
  units: number
  recordedAt: string
}
const healthChecks = { schema: '销售视图结构', batch: '完整账本批次' } as const
interface Check {
  requested: number; reads: number; joined: number; timedOut: number; failures: number; waiting: number
}
interface Operations {
  ledger?: {
    schema: Check; batch: Check; limit: number; active: number; peak: number; waiting: number
    timedOut: number; unavailable: number
  }
  models: { revision: number; current: Model; available: string[]; prompts: string[]; manage: boolean }
  events: Event[]
  totals: { events: number; calls: number; errors: number; slow: number; tokens: number }
  queue: { running: number; waiting: number; capacity: number }
  cache: { entries: number; hits: number; misses: number; windows: number; scans: number; reused: number }
}
const info = ref<Operations>()
const selected = ref<Model>()
const busy = ref(false)
const warning = ref('')
const message = ref('')
const monitor = ref(false)
const alerts = ref(false)
const term = ref('')
const group = ref('')
const order = ref('recent')
const filtered = computed(() => {
  const events =
    info.value?.events.filter(
      (e) =>
        (!alerts.value ||
          e.elapsed > 5000 ||
          /^[45]/.test(e.outcome) ||
          ['FAILED', 'DENIED', 'REJECTED', 'INTERRUPTED'].includes(e.outcome)) &&
        (!group.value || group.value === e.category) &&
        [String(e.user), e.outcome, e.operation].join(' ').toLowerCase().includes(term.value.trim().toLowerCase()),
    ) ?? []
  return order.value === 'slow' ? events.sort((a, b) => b.elapsed - a.elapsed) : events
})
const p95 = computed(() => {
  const times = filtered.value.map((e) => e.elapsed).sort((a, b) => a - b)
  return times.length ? times[Math.ceil(times.length * 0.95) - 1] + ' ms' : '—'
})
const category: Record<string, string> = { API: '接口', MODEL: '模型', TASK: '后台任务' }
async function load(change = false) {
  if (busy.value) return
  busy.value = true
  warning.value = message.value = ''
  try {
    if (change) await api('operations/model', { revision: info.value?.models.revision, choice: selected.value })
    const result = await api<Operations>('operations')
    if (!selected.value || change || !monitor.value || result.models.revision !== info.value?.models.revision)
      selected.value = { ...result.models.current }
    info.value = result
    if (change) message.value = '已更新模型与提示版本，下次问数生效。'
  } catch (e) {
    if (e instanceof ApiError && [401, 403].includes(e.status)) {
      info.value = selected.value = undefined
      monitor.value = false
    }
    warning.value =
      e instanceof ApiError && e.status === 409
        ? '配置已变化，请先刷新。'
        : e instanceof ApiError
          ? e.message
          : '暂时无法读取监控。'
  } finally {
    busy.value = false
  }
}
const timer = setInterval(() => {
  if (monitor.value && !document.hidden) load()
}, 15000)
onBeforeUnmount(() => clearInterval(timer))
load()
</script>

<template>
  <main class="center wrap" :aria-busy="busy">
    <div class="head">
      <div>
        <h1>运行管理</h1>
        <p>租户近 24 小时事件统计 · 进程队列与缓存实时状态</p>
      </div>
      <div class="controls">
        <label><input type="checkbox" v-model="monitor" /> 每 15 秒刷新</label>
        <button :disabled="busy" @click="load()">刷新</button>
      </div>
    </div>
    <p v-if="warning" role="alert">{{ warning }}</p>
    <p v-if="message" role="status">{{ message }}</p>
    <template v-if="info">
      <div class="numbers">
        <div class="sheet">
          事件总数<strong>{{ info.totals.events }}</strong>
        </div>
        <div class="sheet">
          服务失败 / 超过 5 秒<strong>{{ info.totals.errors }} / {{ info.totals.slow }}</strong>
        </div>
        <div class="sheet">
          模型调用 / 已上报 Token<strong>{{ info.totals.calls }} / {{ info.totals.tokens }}</strong>
        </div>
        <div class="sheet">
          执行中 / 等待中<strong>{{ info.queue.running }} / {{ info.queue.waiting }}</strong>
        </div>
      </div>
      <section class="sheet options">
        <h2>模型与提示版本</h2>
        <p>
          生效配置 · {{ info.models.current.name }} · {{ info.models.current.prompt }} · 修订
          {{ info.models.revision }}
        </p>
        <div v-if="selected && info.models.available.length && info.models.manage" class="controls">
          <label
            >模型<select v-model="selected.name">
              <option v-for="m in info.models.available" :key="m">{{ m }}</option>
            </select></label
          >
          <label
            >提示版本<select v-model="selected.prompt">
              <option v-for="p in info.models.prompts" :key="p">{{ p }}</option>
            </select></label
          >
          <button class="primary" :disabled="busy" @click="load(true)">应用配置</button>
        </div>
        <p>可选模型由服务器登记。严格版遇到条件不明确时优先澄清。</p>
      </section>
      <details v-if="info.ledger" class="sheet ledger">
        <summary>账本连接与批次复核 · 正在读数 {{ info.ledger.active }} / {{ info.ledger.limit }} · 等待 {{ info.ledger.waiting }}</summary>
        <p>单实例自启动累计。明细读取峰值 {{ info.ledger.peak }}，排队超时 {{ info.ledger.timedOut }} 次，接口捕获数据库异常 {{ info.ledger.unavailable }} 次。</p>
        <div class="checks">
          <section v-for="(label, kind) in healthChecks" :key="kind">
            <b>{{ label }}</b>
            <p>请求 {{ info.ledger[kind].requested }} 次 · 读库 {{ info.ledger[kind].reads }} 次 · 合并 {{ info.ledger[kind].joined }} 次</p>
            <p>当前排队 {{ info.ledger[kind].waiting }} 人 · 等待超时 {{ info.ledger[kind].timedOut }} 次 · 读库失败 {{ info.ledger[kind].failures }} 次</p>
          </section>
        </div>
        <p>只合并同一租户尚未开始的相同检查。业务结果和权限按账号隔离。持续排队时请检查慢查询和数据库负载。</p>
      </details>
      <div class="line">
        <h2>最近 80 条事件</h2>
        <div class="controls">
          <input type="search" aria-label="搜索事件" v-model="term" placeholder="操作、用户编号或状态" />
          <select v-model="group" aria-label="事件类型">
            <option value="">全部类型</option>
            <option v-for="(name, cat) in category" :key="cat" :value="cat">{{ name }}</option>
          </select>
          <select v-model="order" aria-label="事件排序">
            <option value="recent">时间倒序</option>
            <option value="slow">最慢优先</option>
          </select>
        </div>
        <label><input type="checkbox" v-model="alerts" /> 仅异常或慢请求</label>
      </div>
      <p>
        筛选结果 {{ filtered.length }} 条 · 选中范围 P95 {{ p95 }} · 队列占用 {{ info.queue.waiting }} /
        {{ info.queue.capacity }}
      </p>
      <p>
        批次缓存 · {{ info.cache.entries }} 条，命中 {{ info.cache.hits }} 次，未命中 {{ info.cache.misses }} 次
      </p>
      <p v-if="info.cache.scans" class="ledger-totals">
        已封账日汇总 · 保留 {{ info.cache.windows }} 批，读取明细 {{ info.cache.scans }} 次，复用 {{ info.cache.reused }} 次。按账号隔离，统计自进程启动。
      </p>
      <div class="sheet table">
        <table>
          <thead>
            <tr>
              <th>时间</th>
              <th>用户</th>
              <th>类型</th>
              <th>操作</th>
              <th>状态</th>
              <th>耗时 ms</th>
              <th>Token</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(e, i) in filtered" :key="i">
              <td>{{ new Date(e.recordedAt).toLocaleString('zh-CN') }}</td>
              <td>{{ e.user }}</td>
              <td>{{ category[e.category] ?? e.category }}</td>
              <td>{{ e.operation }}</td>
              <td>{{ e.outcome }}</td>
              <td>{{ e.elapsed }}</td>
              <td>{{ e.units || '—' }}</td>
            </tr>
          </tbody>
        </table>
        <p v-if="!filtered.length" class="empty">暂无匹配事件</p>
      </div>
    </template>
  </main>
</template>
<style scoped>
@media (max-width: 480px) {
  .center .numbers {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .center .numbers strong {
    font-size: 20px;
    overflow-wrap: anywhere;
  }
}
.ledger { padding: 14px 18px; font-size: 14px; margin-bottom: 24px; }
.ledger summary { cursor: pointer; font-weight: 600; }
.ledger .checks { display: grid; grid-template-columns: repeat(auto-fit,minmax(min(100%,320px),1fr)); gap: 12px; }
.ledger section { padding: 12px; background: var(--wash); border-radius: 6px; }
.ledger p { margin: 8px 0; line-height: 1.6; }
.numbers {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(176px, 1fr));
  gap: 12px;
}
.numbers .sheet,
.options {
  padding: 18px;
  font-size: 13px;
}
.numbers strong {
  display: block;
  font-size: 26px;
  margin-top: 8px;
}
.options {
  margin: 18px 0 28px;
}
p,
label {
  font-size: 13px;
}
.options select {
  margin-left: 10px;
}
</style>
