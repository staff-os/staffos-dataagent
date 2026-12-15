<script setup lang="ts">
import SourceMigration from './SourceMigration.vue'
import ModelVersions from './ModelVersions.vue'
import ModelMap from './ModelMap.vue'
import Acceleration from './Acceleration.vue'
import ExecutionPlan from './ExecutionPlan.vue'
import { computed, ref } from 'vue'
import { api, ApiError } from '../sales'
import { roles, type Asset, type Dataset, type Directory } from '../data'
import type { Library } from '../metrics'
import { completeness, impact, type Profile } from './catalog'

const props = defineProps<{ item: Asset<Dataset>; directory: Directory; library?: Library }>()
const emit = defineEmits<{ done:[message:string];restore:[version:number];preview:[version:number];metrics: [id: string]; revoked: [] }>()
const profile = ref<Profile>()
const pending = ref(false)
const error = ref('')
const search = ref('')
const role = ref('')
const definition = computed(() => props.item.body.published!)
const related = computed(() => impact(props.item, [...(props.library?.current??[]),...(props.library?.retained??[])], props.directory.policies))
const missing = computed(() => profile.value?.columns.filter((c) => c.missing > 0).length)
const columns = computed(() =>
  definition.value.fields
    .filter(
      (field) =>
        (!role.value || field.role === role.value) &&
        (field.key + field.name).toLowerCase().includes(search.value.toLowerCase().trim()),
    )
    .map((field) => ({ field, stats: profile.value?.columns.find((s) => s.field.key === field.key) })),
)
async function inspect() {
  pending.value = true
  profile.value = undefined
  error.value = ''
  try {
    profile.value = await api<Profile>('data/profile', { id: props.item.id, version: props.item.body.version })
  } catch (e) {
    if (e instanceof ApiError && [401, 403].includes(e.status)) emit('revoked')
    error.value = '无法完成检查，请核实视图权限、版本与批次后重试。'
  } finally {
    pending.value = false
  }
}
</script>

<template>
  <section class="inspector sheet" :aria-busy="pending" aria-label="数据集详情">
    <div class="rail">
      <div>
        <small>来源视图</small><b>{{ definition.view }}</b>
      </div>
      <i>→</i>
      <div>
        <small>已发布版本</small><b>{{ definition.name }} · v{{ item.body.version }}</b>
      </div>
      <template v-if="library">
        <i>→</i
        ><button class="linkage" @click="emit('metrics', item.id)">
          <small>关联指标</small><b>{{ related.metrics.length }} 项 · 查看口径 ↗</b>
        </button>
      </template>
      <div v-if="directory.canAuthorize">
        <small>扩展明细授权</small><b>{{ related.policies.length }} 条策略</b>
      </div>
    </div>
    <ModelMap v-if="directory.canManage || directory.canPublish" :key="item.id+'@'+item.body.version"
      :directory="directory" :model="definition" :library="library" :id="item.id" :version="item.body.version" />
    <ModelVersions @done="emit('done',$event)" @revoked="emit('revoked')" :item="item" :directory="directory" @restore="emit('restore',$event)" @preview="emit('preview',$event)" />
    <SourceMigration v-if="directory.canManage && directory.canProfile && definition.source!=='ledger'"
      :key="'migrate-'+item.id+'-'+item.revision" :item="item" :directory="directory" @done="emit('done',$event)" @revoked="emit('revoked')" />
    <Acceleration v-if="directory.canAccelerate && definition.source !== 'ledger'" :key="item.id+'@'+item.body.version" :id="item.id" :version="item.body.version" :model="definition" :quality="directory.canProfile" @revoked="emit('revoked')" />
    <ExecutionPlan v-if="directory.canManage && directory.canProfile && directory.canPreview && definition.source !== 'ledger'"
      :key="item.id+'@'+item.body.version" :id="item.id" :version="item.body.version" :model="definition" @revoked="emit('revoked')" />
    <div class="quality-tools">
      <h2>字段与质量</h2>
      <input type="search" placeholder="查找字段或业务名" v-model="search" aria-label="查找字段" />
      <select v-model="role" aria-label="字段角色">
        <option value="">所有角色</option>
        <option v-for="(value, k) in roles" :key="k" :value="k">{{ value }}</option>
      </select>
      <button v-if="directory.canProfile" class="primary" @click="inspect" :disabled="pending">
        {{ pending ? '统计中…' : profile ? '重新检查' : '运行质量检查' }}
      </button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <div class="quality-state" v-if="profile" role="status">
      <b>{{ profile.rows === profile.limit ? '抽样上限' : '可见记录' }} {{ profile.rows.toLocaleString() }} 行</b>
      <span v-if="profile.rows">{{ missing }} 个字段含空值</span>
      <span v-else>没有符合当前权限及批次的记录，无法判断质量</span>
      <span>检查于 {{ new Date(profile.checkedAt).toLocaleString('zh-CN') }}</span>
    </div>
    <p v-else-if="directory.canProfile">
      按当前授权检查最多 10,000 行。记录包含视图内的失败事件，统计口径与成功入账指标不同。
    </p>
    <div class="table">
      <table>
        <thead>
          <tr>
            <th>业务字段</th>
            <th>类型</th>
            <th>角色</th>
            <th v-if="profile">非空率</th>
            <th v-if="profile">不同值</th>
            <th v-if="profile">最小值 / 最大值</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="{ field, stats } in columns" :key="field.key">
            <td>
              <b>{{ field.name }}</b
              ><small>{{ field.key }}</small>
              <small v-if="field.description">{{ field.description }}</small>
            </td>
            <td>{{ field.type }}</td>
            <td>{{ roles[field.role] }}</td>
            <template v-if="profile && stats">
              <td>
                <meter
                  max="100"
                  :value="profile.rows ? 100 * (1 - stats.missing / profile.rows) : 0"
                  :aria-label="field.name + ' 非空率'"
                />
                {{ completeness(profile.rows, stats.missing) }}<small>空值 {{ stats.missing }}</small>
              </td>
              <td>{{ stats.distinctValues }}</td>
              <td>
                {{ stats.low ?? '—' }}<small>{{ stats.high ?? '—' }}</small>
              </td>
            </template>
          </tr>
        </tbody>
      </table>
      <p v-if="!columns.length" class="empty">没有匹配字段，请调整搜索条件。</p>
    </div>
  </section>
</template>

<style scoped>
.inspector {
  margin-top: 22px;
  overflow: hidden;
}
.rail,
.quality-tools,
.quality-state {
  display: flex;
  align-items: center;
  gap: 15px;
  flex-wrap: wrap;
}
.rail {
  padding: 20px 24px;
  border-bottom: 1px solid var(--border);
  background: var(--wash);
  gap: 20px 32px;
}
.rail i {
  color: var(--muted);
  font-style: normal;
}
.rail b,
.rail small,
td small {
  display: block;
  text-align: left;
}
.rail b {
  font-size: 14px;
  margin-top: 4px;
}
.rail small,
td small {
  font-size: 12px;
  color: var(--muted);
  padding: 0;
  background: transparent;
}
.linkage {
  border: 0;
  background: none;
  color: var(--accent);
  padding: 0;
}
.quality-tools {
  padding: 22px 22px 12px;
}
.quality-tools h2 {
  margin-right: auto;
}
.quality-tools input {
  width: 190px;
}
.inspector > p,
.quality-state {
  margin: 0 22px 16px;
  font-size: 13px;
}
meter {
  width: 58px;
  accent-color: var(--accent);
}
td b {
  font-weight: 550;
}
@media (max-width: 680px) {
  .rail i {
    display: none;
  }
  .quality-tools input {
    width: 100%;
  }
  .rail {
    gap: 12px;
  }
}
</style>
