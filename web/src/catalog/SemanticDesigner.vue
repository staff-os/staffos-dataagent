<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import { api, ApiError } from '../sales'
import type { Definition } from '../data'
import { ops, type Spec } from '../metrics'
type Proposal = { spec: Spec; checks: string[]; conflict: boolean }
const props = defineProps<{ models: Record<string, Definition>; scope: string }>()
const emit = defineEmits<{ adopt: [s: Spec]; close: [] }>()
const model = ref(
  Object.keys(props.models).find((key) => key.split('@')[0] === props.scope) ?? Object.keys(props.models)[0],
)
const source = computed(() => props.models[model.value])
const fields = ref<string[]>([])
const items = ref<Proposal[]>([])
const loading = ref(false)
const error = ref('')
watch(source, () => {
  fields.value = []
})
watch(fields, () => {
  items.value = []
  error.value = ''
})
async function generate() {
  if (loading.value || !source.value) return
  const [dataset, version] = model.value.split('@')
  const selected = fields.value
  loading.value = true
  error.value = ''
  items.value = []
  try {
    const result = await api<Proposal[]>('metrics/suggest', {
      dataset,
      version: Number(version),
      fields: selected,
    })
    if (fields.value === selected) items.value = result
  } catch (e) {
    error.value =
      e instanceof ApiError && e.status === 502
        ? '模型返回的定义不完整或运算不适用。请减少字段重试。'
        : e instanceof ApiError && e.status === 429
          ? '本月额度不足，请检查个人用量。'
          : '未能生成建议，请确认权限和模型状态。仍可手工新建指标。'
  } finally {
    loading.value = false
  }
}
</script>
<template>
  <section class="sheet design" aria-label="智能语义">
    <div class="line">
      <h2>智能语义</h2>
      <button @click="emit('close')">收起</button>
    </div>
    <div class="columns">
      <fieldset :disabled="loading">
        <label
          >已发布模型<select v-model="model">
            <option v-for="(d, key) in models" :value="key" :key="key">
              {{ d.name }} · v{{ key.split('@')[1] }}
            </option>
          </select></label
        >
        <p>{{ source?.grain || '数据粒度未填写，请核实每行的业务含义' }}</p>
        <div class="fields">
          <label v-for="f in source?.fields" :key="f.key"
            ><input
              type="checkbox"
              v-model="fields"
              :value="f.key"
              :disabled="fields.length >= 4 && !fields.includes(f.key)"
            />{{ f.name }}<small>{{ f.type }}</small></label
          >
        </div>
        <button class="primary" :disabled="!fields.length || loading" @click="generate">
          {{ loading ? '正在生成…' : '生成指标建议' }} · {{ fields.length }}/4
        </button>
      </fieldset>
      <div class="suggestions" aria-live="polite">
        <p v-if="error" role="alert">{{ error }}</p>
        <template v-else-if="!items.length"
          ><h3>{{ loading ? '正在核对字段与运算' : '哪些字段可以成为指标？' }}</h3>
          <p>选择金额字段可建议求和或均值，选择客户编号可建议去重计数。</p>
          <p>
            模型将读取所选字段的名称、描述、角色、模型名称与粒度，以及已发布指标的名称和同义词。不会发送明细行。
          </p></template
        >
        <article v-for="p in items" :key="p.spec.field ?? ''">
          <div class="line">
            <strong>{{ p.spec.name }}</strong
            ><button @click="emit('adopt', p.spec)">核对并编辑</button>
          </div>
          <b
            >{{ ops[p.spec.op] }}（{{ source?.fields.find((f) => f.key === p.spec.field)?.name }}） ·
            {{ p.spec.unit }}</b
          >
          <p>{{ p.spec.meaning }}</p>
          <p>同义词 · {{ p.spec.aliases.join('、') }}</p>
          <small>{{ p.checks.join('。') }}</small>
        </article>
      </div>
    </div>
  </section>
</template>
<style scoped>
article strong {font-size:16px;margin:0}
.design {
  margin: 16px 0;
}
.columns {
  display: grid;
  grid-template-columns: minmax(240px, 35%) 1fr;
  gap: 24px;
}
fieldset {
  padding: 0;
  min-width: 0;
  border: 0;
  display: grid;
  gap: 10px;
  align-content: start;
}
.fields,
.suggestions {
  max-height: 330px;
  overflow: auto;
}
.fields label {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px;
  border-bottom: 1px solid #e6ebe9;
  cursor: pointer;
}
.fields label:has(input:checked) {
  background: #e4f4ee;
}
.fields small {
  margin-left: auto;
  color: #607670;
}
.fields input {
  width: auto;
  min-height: 0;
}
.suggestions {
  background: #f6f9f8;
  border-radius: 10px;
  padding: 16px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
article + article {
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid #dbe5e1;
}
article small {
  color: #875113;
}
article b {
  color: #116859;
  font-size: 13px;
}
@media (max-width: 760px) {
  .columns {
    grid-template-columns: 1fr;
  }
}
</style>
