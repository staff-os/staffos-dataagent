<script setup lang="ts">
import { predicateText } from './metricFilters'
import { computed } from 'vue'
import type { Definition } from '../data'
import { key, ops, type Library, type Release } from '../metrics'

const props = defineProps<{ metric: Release; library: Library; dataset?: Definition }>()
const emit = defineEmits<{ close: []; open: [value: Release] }>()
const all = computed(
  () => new Map([...props.library.history, ...(props.library.retained??[]), ...props.library.current].map((item) => [key(item), item])),
)
const trace = computed(() => {
  const rows: { code: string; depth: number; item?: Release }[] = []
  const visited = new Set<string>()
  function collect(code: string, depth: number) {
    if (visited.has(code)) return
    visited.add(code)
    const item = all.value.get(code)
    rows.push({ code, depth, item })
    for (const id of [item?.spec.left, item?.spec.right]) if (id) collect(id, depth + 1)
  }
  collect(key(props.metric), 0)
  return rows
})
const parents = computed(() =>
  props.library.current.filter((r) => [r.spec.left, r.spec.right].includes(key(props.metric))),
)
const name = (k: string | null) => (k && all.value.get(k)?.spec.name) || k
</script>
<template>
  <section class="sheet lineage" aria-label="指标依赖">
    <div class="line">
      <div>
        <h2>{{ metric.spec.name }} · v{{ metric.version }}</h2>
        <p>{{ dataset?.name }} v{{ metric.spec.version }} · {{ metric.spec.unit }} · {{ metric.spec.meaning }}</p>
      </div>
      <button @click="emit('close')">收起依赖</button>
    </div>
    <div class="path">
      <div v-for="row in trace" :key="row.code" :style="{ marginInlineStart: Math.min(row.depth, 4) * 18 + 'px' }">
        <span
          >{{ row.depth ? '↳ ' : '' }}{{ row.item?.spec.name ?? '依赖版本当前不可见' }}
          <small>{{ row.code }}</small></span
        >
        <span v-if="row.item"
          >{{ ops[row.item.spec.op] }} ·
          <template v-if="row.item.spec.field"
            >{{ dataset?.view }}.{{ row.item.spec.field }}
            <b v-if="row.item.spec.filter || row.item.spec.conditions"> · {{ predicateText(row.item.spec,dataset?.fields) }}</b>
          </template>
          <template v-else
            >{{ name(row.item.spec.left) }} / {{ name(row.item.spec.right) }}（左、右输入）</template
          >
        </span>
      </div>
    </div>
    <div class="downstream">
      直接引用此版本的在用指标
      <span v-if="!parents.length">暂无</span>
      <button v-for="r in parents" :key="key(r)" @click="emit('open', r)">
        {{ r.spec.name }} v{{ r.version }} ↗
      </button>
    </div>
    <p>
      复核依据 · {{ metric.evidence || '未提供' }}
      <template v-if="metric.reviewer"> · 复核人 {{ metric.reviewer }}</template>
    </p>
  </section>
</template>
<style scoped>
.lineage {
  margin: 0 0 18px;
  padding: 20px;
}
.path {
  margin: 18px 0;
  border-left: 2px solid var(--accent);
  padding-left: 12px;
}
.path div {
  display: grid;
  grid-template-columns: minmax(145px, 1fr) 2fr;
  padding: 10px 12px;
  gap: 12px;
  background: var(--wash);
  font-size: 13px;
  overflow-wrap: anywhere;
  margin-top: 4px;
}
small,
.path div > span + span {
  color: var(--muted);
}
.downstream {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 13px;
  margin-bottom: 12px;
}
@media (max-width: 700px) {
  .path div {
    grid-template-columns: 1fr;
  }
}
</style>
