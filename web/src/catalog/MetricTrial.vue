<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, ApiError } from '../sales'
import { type Asset, type Field } from '../data'
import { type Draft, type Result, shift, fmt, ops } from '../metrics'

type Comparison = { draft: Result; published?: Result; reason: string }
const props = defineProps<{ item: Asset<Draft>; fields: Field[]; end: string }>()
const emit = defineEmits<{ revoked: [] }>()
const spec = props.item.body.draft
const dates = props.fields.filter((f) => f.role === 'TIME')
const dims = props.fields.filter((f) => f.role === 'DIMENSION')
const group = ref(''),
  filter = ref(''),
  value = ref('')
const time = ref(dates[0]?.key ?? ''),
  start = ref(shift(props.end, -7)),
  until = ref(props.end)
const loading = ref(false),
  issue = ref(''),
  report = ref<Comparison>()
watch([group, filter, value, time, start, until], () => {
  report.value = undefined
  issue.value = ''
})
const rows = computed(() => {
  const r = report.value
  if (!r) return []
  const old = new Map(r.published?.rows.map((row) => [JSON.stringify(row.labels), row]))
  return [r.draft.total, ...r.draft.rows].map((row) => {
    const name = row.labels.length ? row.labels.map((v) => v ?? '空值').join(' / ') : '合计'
    const before = (row.labels.length ? old.get(JSON.stringify(row.labels)) : r.published?.total)?.value ?? null
    return {
      name,
      before,
      after: row.value,
      delta: before == null || row.value == null ? null : row.value - before,
    }
  })
})
async function trial() {
  if (loading.value) return
  loading.value = true
  issue.value = ''
  report.value = undefined
  try {
    report.value = await api<Comparison>('metrics/trial', {
      id: props.item.id,
      revision: props.item.revision,
      group: group.value || null,
      filters: filter.value ? { [filter.value]: value.value } : {},
      time: time.value || null,
      start: time.value ? start.value : null,
      end: time.value ? until.value : null,
    })
  } catch (e) {
    const status = e instanceof ApiError ? e.status : 0
    if (status === 401 || status === 403) {
      emit('revoked')
      return
    }
    issue.value =
      status === 409
        ? '草稿、可用批次或版本已变化，请重新核对。'
        : '无法试算，请确认时间和筛选值，或缩小范围至 500 组以内。'
  } finally {
    loading.value = false
  }
}
</script>
<template>
  <section class="trial" aria-label="草稿试算">
    <b>发布前试算</b>
    <p>
      使用已保存的修订 {{ item.revision }} · {{ spec.name }} · {{ ops[spec.op] }} ·
      {{ spec.unit }}。本次编辑未保存的修改不参与试算。
    </p>
    <fieldset :disabled="loading">
      <label
        >试算维度<select v-model="group">
          <option value="">只看合计</option>
          <option v-for="d in dims" :key="d.key" :value="d.key">{{ d.name }}</option>
        </select></label
      >
      <label v-if="dates.length"
        >试算时间<select v-model="time">
          <option value="">全部可用日期</option>
          <option v-for="d in dates" :key="d.key" :value="d.key">{{ d.name }}</option>
        </select></label
      >
      <template v-if="time">
        <label>起始日期<input type="date" v-model="start" /></label>
        <label>截止日期（不含）<input type="date" v-model="until" /></label>
      </template>
      <label v-if="dims.length"
        >限定维度<select v-model="filter" @change="value = ''">
          <option value="">全部</option>
          <option v-for="d in dims" :key="d.key" :value="d.key">{{ d.name }}</option>
        </select></label
      >
      <label v-if="filter">限定值<input v-model.trim="value" maxlength="64" /></label>
      <button
        type="button"
        :disabled="(!!filter && !value) || (!!time && (!start || !until || start >= until))"
        @click="trial"
      >
        {{ loading ? '试算中…' : '试算已保存口径' }}
      </button>
    </fieldset>
    <p v-if="issue" role="alert">{{ issue }}</p>
    <template v-if="report">
      <p>
        {{ report.draft.dataset }} · {{ report.draft.batch ?? '实时查询' }} ·
        {{ report.reason || '同批次对账，差额为草稿减生效值' }}
      </p>
      <div class="table">
        <table>
          <thead>
            <tr>
              <th>分组</th>
              <th v-if="report.published">生效 v{{ report.published.metric.version }}</th>
              <th>草稿</th>
              <th v-if="report.published">差额</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(r, i) in rows" :key="i">
              <td>{{ r.name }}</td>
              <td v-if="report.published">{{ fmt(r.before, spec.unit) }}</td>
              <td>{{ fmt(r.after, spec.unit) }}</td>
              <td v-if="report.published">{{ fmt(r.delta, spec.unit === '%' ? ' 个百分点' : spec.unit) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="report.draft.total.value == null">本次没有可计算的值，请检查数据范围及分母。</p>
    </template>
  </section>
</template>
<style scoped>
.trial {
  background: var(--wash);
  border-radius: 10px;
  padding: 14px;
  margin: 12px 0;
  min-width: 0;
}
.trial fieldset {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(170px, 100%), 1fr));
  align-items: end;
  gap: 10px;
  padding: 0;
}
.trial fieldset label {
  display: grid;
  grid-template-columns: 1fr;
  gap: 4px;
  font-size: 13px;
}
.trial select,
.trial input {
  width: 100%;
  min-width: 0;
}
p {
  color: var(--muted);
  font-size: 13px;
  margin: 8px 0;
}
.table {
  overflow: auto;
  max-height: 270px;
}
.trial table {
  margin: 0;
  width: 100%;
  font-size: 13px;
}
.trial td,
.trial th {
  text-align: right;
  white-space: nowrap;
  padding: 8px;
}
.trial td:first-child,
.trial th:first-child {
  text-align: left;
}
tbody tr:first-child {
  font-weight: 600;
  background: var(--active);
}
</style>
