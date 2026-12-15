<script setup lang="ts">
import { ref } from 'vue'
import { api, ApiError } from '../sales'
import { type Profile, completeness } from './catalog'
const props = defineProps<{ id: string; revision: number }>()
const emit = defineEmits<{ revoked: [] }>()
const result = ref<Profile>(),
  pending = ref(false),
  error = ref('')
async function check() {
  pending.value = true
  result.value = undefined
  error.value = ''
  try {
    result.value = await api<Profile>('data/publish', { action: 'preflight', ...props })
  } catch (e) {
    if (e instanceof ApiError && [401, 403].includes(e.status)) {
      emit('revoked')
      return
    }
    error.value =
      e instanceof ApiError && e.status === 409
        ? '草稿或上游已变化，请刷新后重试。'
        : '预检失败，请核对字段与关联键。'
  } finally {
    pending.value = false
  }
}
</script>
<template>
  <section class="review preflight">
    <button type="button" :disabled="pending" @click="check">{{ pending ? '预检中…' : '预检草稿质量' }}</button>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="result">
      <p role="status">
        拟发布 v{{ result.version }} · {{ result.rows === result.limit ? '已达抽样上限' : '可见记录' }}
        {{ result.rows }} 行 · {{ result.columns.filter((c) => c.missing).length }} 个字段含空值
      </p>
      <div v-if="result.rows" class="table">
        <table>
          <thead>
            <tr>
              <th>字段</th>
              <th>完整率</th>
              <th>空值</th>
              <th>不同值</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="s in result.columns" :key="s.field.key">
              <td>{{ s.field.name }}</td>
              <td>{{ completeness(result.rows, s.missing) }}</td>
              <td>{{ s.missing }}</td>
              <td>{{ s.distinctValues }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else>当前范围没有可见记录，请核实来源批次和权限。</p>
    </template>
    <p v-else>按当前权限检查待发布的定义，最多 10,000 行，不改变发布状态。</p>
  </section>
</template>
<style scoped>
.preflight .table {
  max-height: 240px;
  overflow: auto;
}
.preflight p {
  margin-top: 6px;
  font-size: 13px;
}
</style>
