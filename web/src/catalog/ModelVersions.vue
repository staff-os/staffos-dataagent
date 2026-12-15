<script setup lang="ts">
import VersionGate from './VersionGate.vue'
import { computed, ref } from 'vue'
import { type Asset, type Dataset, type Directory } from '../data'
import { fieldChanges, hasChanges } from './catalog'
const props = defineProps<{ item: Asset<Dataset>; directory: Directory }>()
const emit = defineEmits<{ done:[message:string]; revoked:[];restore: [version: number]; preview: [version: number] }>()
const choices = computed(() =>
  Object.entries(props.directory.modelDefinitions)
    .filter(([k]) => k.startsWith(props.item.id + '@'))
    .map(([k, def]) => ({ version: Number(k.split('@')[1]), def }))
    .sort((a, b) => b.version - a.version),
)
const selected = ref<number>()
const older = computed(
  () => choices.value.find((x) => x.version === selected.value) ?? choices.value[1] ?? choices.value[0],
)
const changes = computed(() => (older.value ? fieldChanges(older.value.def, props.item.body.published!) : []))
const draftBusy = computed(() => props.item.body.submittedBy != null || hasChanges(props.item))
</script>
<template>
  <details v-if="older" class="versions">
    <summary>版本对比 · {{ choices.length }} 个可用版本</summary>
    <div class="tools">
      <label
        >对比版本
        <select :value="older.version" @change="selected = Number(($event.target as HTMLSelectElement).value)">
          <option v-for="it in choices" :key="it.version" :value="it.version">
            v{{ it.version }} · {{ it.def.name }}
          </option>
        </select></label
      >
      <span>与当前 v{{ item.body.version }} 对比 · {{ changes.length }} 项变化</span>
      <button v-if="directory.canPreview" @click="emit('preview', older.version)">预览所选版本</button>
      <button
        v-if="directory.canManage && older.version < item.body.version"
        :disabled="draftBusy"
        @click="emit('restore', older.version)"
      >
        恢复为新草稿
      </button>
    </div>
    <div class="versions-grid">
      <div v-for="(d, i) in [older.def, item.body.published!]" :key="i">
        <b>{{ i ? '当前版本' : '所选版本' }} · {{ d.name }}</b>
        <p>{{ d.view }} · {{ d.fields.length }} 个字段</p>
        <p>{{ d.grain || '未填写粒度' }}</p>
        <p v-if="d.join">关联 {{ 1 + (d.join.extra?.length ?? 0) }} 张维表</p>
      </div>
    </div>
    <ul v-if="changes.length">
      <li v-for="(change, i) in changes" :key="i">{{ change }}</li>
    </ul>
    <p v-else>{{ choices.length === 1 ? '当前只有一个可用版本。' : '两版可见字段与模型定义一致。' }}</p>
    <VersionGate v-if="item.id!=='sales' && directory.canManage" :item="item" :directory="directory" :target="older.version" :blocked="draftBusy"
      @done="emit('done',$event)" @revoked="emit('revoked')" />
    <p v-if="draftBusy">已有未发布改动，请先处理原草稿。</p>
    <p v-else-if="directory.canManage && choices.length > 1">
      恢复只创建草稿，仍需提交复核。原授权和引用保持不变。
    </p>
  </details>
</template>
<style scoped>
.versions {
  border-block: 1px solid var(--border);
  padding: 12px 0;
  margin: 16px 0;
  overflow-wrap: anywhere;
}
summary {
  font-weight: 600;
  cursor: pointer;
}
.tools {
  display: flex;
  gap: 10px;
  align-items: center;
  flex-wrap: wrap;
  margin: 12px 0;
}
label,
select {
  max-width: 100%;
}
.versions-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(230px, 100%), 1fr));
  gap: 12px;
  margin-bottom: 12px;
}
.versions-grid div {
  background: var(--wash);
  padding: 12px;
  border-radius: 8px;
}
p,
span,
li {
  font-size: 13px;
  color: var(--muted);
  margin: 6px 0;
}
</style>
