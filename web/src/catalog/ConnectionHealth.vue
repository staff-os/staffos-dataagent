<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { api, ApiError } from '../sales'
import { checkLabels, type Asset, type ConnectionCheck, type Source } from '../data'

const props = defineProps<{ items: Asset<Source>[]; checks: Record<string, ConnectionCheck>; busy: boolean }>()
const emit = defineEmits<{
  checked: [id: string, result: ConnectionCheck]
  running: [value: boolean]
  revoked: []
  inspect: [item: Asset<Source>]
}>()
const available = computed(() => props.items.filter((s) => !s.body.disabled))
function last(s: Asset<Source>) {
  const check = props.checks[s.id]
  return check?.sourceRevision === s.revision ? check : null
}
const healthy = computed(() => available.value.filter((s) => last(s)?.state === 'READY').length)
const unchecked = computed(() => available.value.filter((s) => !last(s)).length)
type Row = { source: Asset<Source>; issue: string; result?: ConnectionCheck }
const rows = ref<Row[]>([])
const failures = computed(() => rows.value.filter((r) => r.issue))
const total = ref(0),
  current = ref(''),
  stop = ref(false)
let disposed = false
onBeforeUnmount(() => {
  disposed = true
})
async function run(targets: Asset<Source>[]) {
  if (props.busy || current.value || !targets.length) return
  const queue = [...targets]
  rows.value = []
  total.value = queue.length
  stop.value = false
  emit('running', true)
  try {
    for (const source of queue) {
      if (disposed || stop.value) break
      current.value = source.body.name
      try {
        const result = await api<ConnectionCheck>('data/manage', {
          action: 'diagnose',
          id: source.id,
          revision: source.revision,
        })
        if (disposed) return
        emit('checked', source.id, result)
        rows.value.push({ source, result, issue: result.state === 'READY' ? '' : checkLabels[result.state] })
      } catch (e) {
        if (disposed) return
        if (e instanceof ApiError && [401, 403].includes(e.status)) {
          rows.value = []
          emit('revoked')
          return
        }
        rows.value.push({
          source,
          issue:
            e instanceof ApiError && e.status === 409 ? '连接配置已变化，请刷新列表' : '检查未完成，请稍后重试',
        })
      }
    }
  } finally {
    current.value = ''
    if (!disposed) emit('running', false)
  }
}
</script>
<template>
  <section class="health" aria-label="连接巡检">
    <div class="summary">
      <div>
        <b>连接巡检</b><span>正常 {{ healthy }}</span
        ><span>待检查 {{ unchecked }}</span
        ><span :class="{ alert: available.length - healthy - unchecked }"
          >异常 {{ available.length - healthy - unchecked }}</span
        ><span>跳过已停用 {{ items.length - available.length }}</span>
      </div>
      <button v-if="current" @click="stop = true" :disabled="stop">
        {{ stop ? '当前项完成后停止' : '停止后续检查' }}
      </button>
      <button v-else @click="run(available)" :disabled="busy || !available.length">
        检查筛选结果（{{ available.length }}）
      </button>
    </div>
    <template v-if="total">
      <div class="summary">
        <span role="status"
          >{{ current ? '检查中 · ' + current : rows.length < total ? '已停止' : '检查完成' }}　{{ rows.length }} /
          {{ total }}　异常 {{ failures.length }}</span
        >
        <div v-if="!current">
          <button v-if="failures.length" :disabled="busy" @click="run(failures.map((r) => r.source))">
            重试失败项
          </button>
          <button @click="total = 0">收起结果</button>
        </div>
      </div>
      <progress v-if="current" :value="rows.length" :max="total" />
      <div class="outcomes">
        <details v-for="r in rows" :key="r.source.id" :open="!!r.issue">
          <summary>
            {{ r.source.body.name }}　<span :class="{ alert: r.issue }">{{ r.issue || '通过' }}</span> · 已检查
            {{ r.result?.views?.length ?? 0 }} 个视图
          </summary>
          <p v-for="v in r.result?.views" :key="v.view">
            {{ v.view }} · {{ v.state === 'READY' ? v.fieldCount + ' 个字段' : checkLabels[v.state] }} ·
            {{ v.millis }} ms
          </p>
          <p v-if="r.result?.state === 'DATABASE_UNAVAILABLE'">数据库连接失败，未继续读取其余视图。</p>
          <button :disabled="busy" @click="emit('inspect', r.source)">查看连接与下游模型</button>
        </details>
      </div>
    </template>
  </section>
</template>
<style scoped>
.health {
  padding: 14px 16px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--paper);
  margin: 0 0 14px;
  font-size: 14px;
}
.summary,
.summary div {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 16px;
}
.summary {
  justify-content: space-between;
}
.summary + .summary {
  margin-top: 10px;
}
span {
  color: var(--muted);
}
.alert {
  color: #b35c27;
  font-weight: 600;
}
progress {
  width: 100%;
  accent-color: var(--accent);
}
.outcomes {
  max-height: 290px;
  overflow: auto;
}
details {
  border-top: 1px solid var(--border);
  padding: 10px 0;
  overflow-wrap: anywhere;
}
summary {
  cursor: pointer;
}
details p {
  margin: 8px 0;
}
</style>
