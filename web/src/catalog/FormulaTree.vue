<script setup lang="ts">
import { predicateText } from './metricFilters'
import { computed } from 'vue'
import { combined, key, ops, type Release, type Spec } from '../metrics'
const props = defineProps<{ definition: Spec; releases: Release[]; editing?: string }>()
const tree = computed(() => {
  const rows: { text: string; depth: number; detail: string; invalid?: boolean }[] = []
  const byKey = new Map(props.releases.map((r) => [key(r), r]))
  function walk(spec: Spec, depth: number, edge: string, path: string[], version?: number) {
    const text = edge + (spec.name || '新指标') + (version ? ' v' + version : '')
    const detail =
      ops[spec.op] +
      ' · ' +
      (spec.unit || '单位待填') +
      (spec.field && !combined(spec.op) ? ' · ' + spec.field : '') +
      (!combined(spec.op) && (spec.filter || spec.conditions) ? ' · ' + predicateText(spec) : '')
    rows.push({ text, depth, detail })
    if (!combined(spec.op)) return
    for (const side of ['left', 'right'] as const) {
      const label = side === 'left' ? '左 · ' : '右 · '
      const id = spec[side]
      const r = id ? byKey.get(id) : undefined
      const reason = !r
        ? id
          ? '版本不可见'
          : '待选择'
        : path.includes(r.code)
          ? '形成循环引用'
          : depth >= 7
            ? '已超过八层'
            : null
      if (r && !reason) walk(r.spec, depth + 1, label, [...path, r.code], r.version)
      else rows.push({ text: label + (reason ?? ''), depth: depth + 1, detail: '', invalid: true })
    }
  }
  walk(props.definition, 0, '', props.editing ? [props.editing] : [])
  return rows
})
</script>
<template>
  <section class="formula" aria-label="指标树预览">
    <b>指标树预览</b>
    <p>可将已发布的组合指标作为子项，保存时锁定所选版本。请核对运算顺序和单位。</p>
    <div
      v-for="(row, i) in tree"
      :key="i"
      :style="{ marginLeft: row.depth * 14 + 'px' }"
      :class="{ invalid: row.invalid }"
    >
      {{ row.text }} <small>{{ row.detail }}</small>
    </div>
  </section>
</template>
<style scoped>
.formula {
  grid-column: 1/-1;
  padding: 14px;
  border: 1px solid var(--border);
  border-radius: 8px;
  max-height: 260px;
  overflow: auto;
}
.formula div {
  padding: 6px 10px;
  border-left: 2px solid var(--accent);
  overflow-wrap: anywhere;
}
p,
small {
  font-size: 12px;
  color: var(--muted);
}
.invalid {
  color: #b35c2b;
}
</style>
