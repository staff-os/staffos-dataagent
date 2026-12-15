<script setup lang="ts">
import { computed, ref } from 'vue'
import { api, ApiError } from '../sales'
import { key, type Library } from '../metrics'
const props = defineProps<{
  id: string
  revision: number
  metric: string
  correct: boolean
  question: string
  library: Library
}>()
const choices = computed(() => {
  const original = props.library.current.find((r) => key(r) === props.metric)?.spec
  return props.library.current.filter(
    (r) =>
      r.spec.dataset === original?.dataset &&
      r.spec.version === original.version &&
      (props.correct ? key(r) === props.metric : key(r) !== props.metric),
  )
})
const phrase = ref(
  props.question
    .replace(/^(上周|本月|上月|本周)/, '')
    .replace(/按.+拆分$/, '')
    .slice(0, 32),
)
const target = ref(props.correct ? props.metric : '')
const note = ref(''),
  pending = ref(false),
  error = ref(''),
  done = ref(false)
async function teach() {
  pending.value = true
  error.value = ''
  try {
    await api('guides/submit', {
      kind: 'KNOWLEDGE',
      turnId: props.id,
      revision: props.revision,
      metric: target.value,
      title: phrase.value,
      source: '问数反馈',
      article: { terms: [phrase.value], explanation: note.value },
    })
    done.value = true
  } catch (e) {
    error.value =
      e instanceof ApiError && e.status === 409 ? '反馈已变化，请重新选择反馈。' : '请核对词语、口径和提交权限。'
  } finally {
    pending.value = false
  }
}
</script>
<template>
  <details class="lesson">
    <summary>将这次反馈转为业务知识</summary>
    <p>只保存你确认的术语和说明。其他人复核发布后，相同数据模型的问数会使用它。请移除客户信息和筛选值。</p>
    <p v-if="done" role="status">已提交复核，可在数据目录查看。</p>
    <form v-else @submit.prevent="teach">
      <label>业务说法<input v-model.trim="phrase" maxlength="32" minlength="2" required /></label>
      <label
        >正确指标<select v-model="target" required>
          <option value="">选择指标</option>
          <option v-for="m in choices" :key="key(m)" :value="key(m)">{{ m.spec.name }}</option>
        </select></label
      >
      <label
        >业务解释<input v-model.trim="note" maxlength="500" required placeholder="说明为什么采用这个口径"
      /></label>
      <button :disabled="pending">提交学习建议</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
  </details>
</template>
<style scoped>
.lesson {
  border-top: 1px solid var(--border);
  margin-top: 16px;
  padding-top: 12px;
}
summary {
  cursor: pointer;
  font-weight: 600;
  color: var(--accent);
}
form {
  display: flex;
  align-items: end;
  gap: 12px;
  flex-wrap: wrap;
}
label {
  display: grid;
  gap: 6px;
  min-width: 140px;
  flex: 1;
}
input,
select {
  width: 100%;
  min-width: 0;
}
</style>
