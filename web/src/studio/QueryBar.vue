<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { key, type Query, type Release } from '../metrics'
import type { Field } from '../data'
import type { Catalog } from '../sales'
const props = defineProps<{ query: Query; fields: Field[]; metrics: Release[]; info: Catalog }>()
const emit = defineEmits<{ change: [query: Query]; metric: [metric: Release] }>()
const copy = () => ({ ...props.query, groups: [...props.query.groups], filters: { ...props.query.filters } })
const draft = ref(copy())
const filter = ref('')
const input = ref('')
const times = computed(() => props.fields.filter((f) => f.role === 'TIME'))
const dimensions = computed(() => props.fields.filter((f) => f.role === 'DIMENSION'))
const values = computed(() =>
  filter.value === 'region' ? props.info.regions : filter.value === 'channel' ? props.info.channels : [],
)
const pending = computed(() => JSON.stringify(draft.value) !== JSON.stringify(props.query))
const invalid = computed(
  () => draft.value.time && (!draft.value.start || !draft.value.end || draft.value.start >= draft.value.end),
)
const name = (k: string) => props.fields.find((f) => f.key === k)?.name ?? k
function reset() {
  draft.value = copy()
  filter.value = input.value = ''
}
watch(() => props.query, reset)
function apply() {
  const plan = copy()
  Object.assign(plan, draft.value)
  if (filter.value && input.value.trim()) plan.filters = { ...plan.filters, [filter.value]: input.value.trim() }
  if (!plan.time) {
    plan.start = null
    plan.end = null
    plan.compare = 'NONE'
  }
  emit('change', plan)
}
function setMetric(event: Event) {
  const target = event.target as HTMLSelectElement
  const item = props.metrics.find((r) => key(r) === target.value)
  target.value = props.query.metric
  if (item) emit('metric', item)
}
</script>
<template>
  <form class="sheet querybar" @submit.prevent="apply">
    <div>
      <label
        >分析指标<select :value="query.metric" aria-label="分析指标" @change="setMetric">
          <option v-for="m in metrics" :value="key(m)" :key="key(m)">{{ m.spec.name }} · v{{ m.version }}</option>
        </select></label
      >
      <label
        >拆分维度<select
          aria-label="拆分维度"
          :value="draft.groups[0] ?? ''"
          @change="
            draft.groups = ($event.target as HTMLSelectElement).value
              ? [($event.target as HTMLSelectElement).value]
              : []
          "
        >
          <option value="">仅看合计</option>
          <option v-for="f in fields" :key="f.key" :value="f.key">{{ f.name }}</option>
        </select></label
      >
      <label v-if="times.length"
        >时间字段<select v-model="draft.time">
          <option :value="null">全部日期</option>
          <option v-for="f in times" :key="f.key" :value="f.key">{{ f.name }}</option>
        </select></label
      >
      <template v-if="draft.time">
        <label>开始日期<input type="date" v-model="draft.start" required /></label>
        <label>截止日（不含）<input type="date" v-model="draft.end" required /></label>
        <label
          >比较方式<select v-model="draft.compare">
            <option value="NONE">不对比</option>
            <option value="PREVIOUS">前一等长区间</option>
            <option value="YEAR">去年同期</option>
          </select></label
        >
      </template>
      <button type="submit" class="primary" :disabled="!!invalid || (!!filter && !input.trim())">应用条件</button>
    </div>
    <div class="filters">
      <button type="button" v-for="(v, k) in draft.filters" :key="k" @click="delete draft.filters[k]">
        {{ name(String(k)) }} · {{ v }} ×
      </button>
      <select aria-label="添加筛选" v-model="filter" @change="input = ''">
        <option value="">＋ 添加筛选</option>
        <option v-for="f in dimensions" :value="f.key" :key="f.key">{{ f.name }}</option>
      </select>
      <template v-if="filter">
        <select v-if="values.length" aria-label="筛选值" v-model="input">
          <option value="">选择取值</option>
          <option v-for="v in values" :key="v">{{ v }}</option>
        </select>
        <input v-else aria-label="筛选值" placeholder="精确匹配" maxlength="64" v-model="input" />
      </template>
      <p v-if="invalid">开始日必须早于截止日。</p>
      <p v-else-if="pending || filter">
        图表仍使用上次条件。<button type="button" @click="reset">撤销修改</button>
      </p>
      <p v-else-if="query.groups.length > 1">当前为联合分组 · {{ query.groups.map(name).join(' × ') }}</p>
      <p v-else>仅统计当前账号获准访问的记录</p>
    </div>
  </form>
</template>
<style scoped>
.querybar {
  padding: 16px 18px;
  display: grid;
  gap: 14px;
}
.querybar > div {
  display: flex;
  align-items: flex-end;
  flex-wrap: wrap;
  gap: 10px;
}
.querybar label {
  display: grid;
  gap: 6px;
  min-width: 100px;
  flex: auto;
  font-size: 12px;
  color: var(--muted);
}
.querybar .filters {
  border-top: 1px solid var(--border);
  padding-top: 10px;
  align-items: center;
}
.querybar .filters select,
.querybar .filters button {
  padding: 6px 9px;
  font-size: 12px;
  background: var(--wash);
  color: var(--accent);
  border-color: transparent;
}
.querybar .filters p {
  margin-left: auto;
  font-size: 12px;
}
@media (max-width: 680px) {
  .querybar label {
    width: 46%;
  }
  .querybar > div > button {
    flex: auto;
  }
}
</style>
