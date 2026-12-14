<script setup lang="ts">
import { computed, ref } from 'vue'
import DatasetInspector from './catalog/DatasetInspector.vue'
import { fieldChanges, hasChanges, impact } from './catalog/catalog'
import type { Library } from './metrics'
import { api, ApiError } from './sales'
import {
  roles,
  type Directory,
  type Asset,
  type Source,
  type Dataset,
  type Field,
  type Policy,
  type Preview,
} from './data'

const props = defineProps<{ section: string; metrics: boolean }>()
const emit = defineEmits<{ metrics: [id: string] }>()
const library = ref<Library>()
const active = ref('')
const state = ref('')
const sourceFilter = ref('')
const revoked = () => {
  directory.value = undefined
  library.value = undefined
  error.value = '权限已变化，请刷新获取当前范围。'
}
const sources = computed(() => props.section === 'sources')
const access = computed(() => props.section === 'access')
const title = computed(() => (sources.value ? '数据源' : access.value ? '数据权限' : '数据集'))
const directory = ref<Directory>()
const busy = ref(false)
const status = ref('')
const error = ref('')
const panel = ref('')
const id = ref<string>()
const revision = ref(0)
const name = ref('')
const binding = ref('')
const source = ref('')
const view = ref('')
const fields = ref<Field[]>([])
const selected = ref<string[]>([])
const preview = ref<Preview>()
const keyword = ref('')
const policy = ref<Policy>()
const candidates = computed(() => directory.value?.datasets.filter((d) => d.body.published) ?? [])
const allowed = computed(() =>
  sources.value
    ? directory.value?.canManage
    : access.value
      ? directory.value?.canAuthorize
      : directory.value?.canManage,
)
const columns = { regions: '区域', channels: '渠道', dimensions: '分组与筛选', metrics: '金额指标' }
const labels: Record<string, string> = {
  NET: '净销售额',
  PAID: '实收金额',
  REFUND: '退款金额',
  REGION: '区域',
  CHANNEL: '渠道',
}
const connection = (key: string) => directory.value?.bindings.find((b) => b.key === key)
const link = (key: string) => directory.value?.sources.find((s) => s.id === key)?.body
const views = computed(() => connection(link(source.value)?.binding ?? '')?.views ?? [])
const results = computed(
  () =>
    directory.value?.datasets.filter((d) => {
      const def = d.body.draft ?? d.body.published
      return (
        def &&
        [def.name, def.view, ...def.fields.map((f) => f.name + ' ' + f.key)]
          .join(' ')
          .toLowerCase()
          .includes(keyword.value.trim().toLowerCase()) &&
        (!sourceFilter.value || def.source === sourceFilter.value) &&
        (!state.value || (state.value === 'open' ? !!d.body.version : hasChanges(d)))
      )
    }) ?? [],
)
const detail = computed(
  () =>
    results.value.find((d) => d.id === active.value && d.body.published) ??
    results.value.find((d) => d.body.published),
)
const editing = computed(() => directory.value?.datasets.find((d) => d.id === id.value))
const draft = computed(() => ({
  name: name.value.trim(),
  source: source.value,
  view: view.value,
  fields: fields.value.filter((f) => selected.value.includes(f.key)),
}))
const changes = computed(() => fieldChanges(editing.value?.body.published, draft.value))
const affected = computed(
  () => editing.value && impact(editing.value, library.value?.current ?? [], directory.value?.policies ?? []),
)
const usedBy = (id: string) =>
  directory.value?.datasets
    .filter((d) => [d.body.published, d.body.draft].some((def) => def?.source === id))
    .map((d) => (d.body.draft ?? d.body.published)?.name)
const policyCount = computed(() => directory.value?.policies.filter((p) => p.body.enabled).length ?? 0)
const badPolicy = computed(
  () =>
    policy.value?.enabled &&
    (Object.keys(columns) as (keyof typeof columns)[]).some((k) => !policy.value![k].length),
)
const schemaFilter = ref('')
const fieldRows = computed(() =>
  fields.value.filter((f) =>
    (f.key + ' ' + f.name).toLowerCase().includes(schemaFilter.value.trim().toLowerCase()),
  ),
)
function close() {
  panel.value = ''
  preview.value = undefined
  error.value = ''
  status.value = ''
}
async function perform(task: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  status.value = error.value = ''
  try {
    await task()
  } catch (e) {
    if (e instanceof ApiError && [401, 403].includes(e.status)) {
      close()
      directory.value = undefined
    }
    const code = e instanceof ApiError ? e.status : 0
    error.value =
      code === 409
        ? '记录已被修改或仍有引用，请刷新后重试。'
        : code === 400
          ? '请检查字段名称、类型、授权选项与数据视图。'
          : code === 503
            ? '连接不可用，请核对服务端配置和视图权限。'
            : e instanceof ApiError
              ? e.message
              : '请求失败，请重新加载。'
  } finally {
    busy.value = false
  }
}
async function refresh() {
  const data = await api<Directory>('data')
  if (props.metrics && !sources.value && !access.value) library.value = await api<Library>('metrics')
  directory.value = data
}
function edit(item?: Asset<Source> | Asset<Dataset> | Asset<Policy>) {
  close()
  schemaFilter.value = ''
  revision.value = item?.revision ?? 0
  id.value = item?.id
  panel.value = (item ? '编辑' : '新增') + title.value
  name.value = ''
  const d = directory.value!
  if (sources.value) {
    const body = item?.body as Source | undefined
    name.value = body?.name ?? ''
    binding.value = body?.binding ?? d.bindings[0].key
  } else if (access.value) {
    policy.value = item
      ? JSON.parse(JSON.stringify(item.body))
      : {
          member: 0,
          subject: 'USER',
          enabled: true,
          regions: [],
          channels: [],
          dimensions: [],
          metrics: [],
          datasets: [],
        }
    if (policy.value) {
      const active = candidates.value.map((d) => d.id + '@' + d.body.version)
      const kept = policy.value.datasets.filter((x) => active.includes(x))
      if (kept.length !== policy.value.datasets.length) status.value = '部分明细授权版本已失效，保存前请重新核对。'
      policy.value.datasets = kept
    }
  } else {
    const def = (item?.body as Dataset | undefined)?.draft
    name.value = def?.name ?? ''
    source.value = def?.source ?? d.sources[0].id
    view.value = def?.view ?? views.value[0]
    fields.value = []
    selected.value = []
    inspect(def?.fields)
  }
}
function changeSource() {
  view.value = views.value[0]
  inspect()
}
function inspect(saved?: Field[]) {
  fields.value = []
  selected.value = []
  if (!view.value) return
  perform(async () => {
    const schema = await api<Field[]>('data/manage', {
      action: 'inspect',
      revision: 0,
      id: source.value,
      view: view.value,
    })
    fields.value = schema.map((f) => saved?.find((x) => x.key === f.key && x.type === f.type) ?? f)
    selected.value = (saved ?? schema).map((f) => f.key)
  })
}
function save(action: string) {
  if (
    action === 'publish' &&
    editing.value?.body.version &&
    !window.confirm('发布后旧版本的授权和指标将无法继续使用。已核对依赖并安排迁移？')
  )
    return
  perform(async () => {
    const base = { action, id: id.value, revision: revision.value }
    if (sources.value) {
      await api('data/manage', {
        ...base,
        source: { binding: binding.value, name: name.value.trim() || (action === 'test' ? '连接检查' : '') },
      })
      if (action === 'test') {
        status.value = '连接成功，授权视图与字段检查通过。'
        return
      }
    } else if (access.value) {
      await api('data/access', { revision: revision.value, policy: policy.value })
    } else {
      const dataset = draft.value
      await api('data/manage', { ...base, dataset })
    }
    close()
    await refresh()
    status.value = action === 'publish' ? '已发布新版本。请复核关联的数据授权。' : '已保存'
  })
}
function remove(item: Asset<Source> | Asset<Dataset>) {
  if (!window.confirm('确定要删除这条记录吗？')) return
  perform(async () => {
    await api('data/manage', {
      action: sources.value ? 'deleteSource' : 'deleteDraft',
      id: item.id,
      revision: item.revision,
    })
    await refresh()
  })
}
function show(item: Asset<Dataset>) {
  close()
  perform(async () => {
    preview.value = await api<Preview>('data/preview', { id: item.id, version: item.body.version })
    panel.value = item.body.published!.name + ' · 已发布 v' + item.body.version
  })
}
perform(refresh)
</script>

<template>
  <main class="center wrap" :aria-busy="busy">
    <div class="head">
      <div>
        <h1>{{ title }}</h1>
        <p>
          {{
            sources
              ? '使用服务器登记的只读连接。测试时会检查全部授权视图。'
              : access
                ? '按 StaffOS 用户或主组织分配数据，个人策略优先。'
                : '维护业务字段和已发布版本。预览最多显示 20 条授权记录。'
          }}
        </p>
      </div>
      <div class="controls">
        <input v-if="!sources && !access" v-model="keyword" placeholder="搜索数据集" type="search" />
        <button :disabled="busy" @click="perform(refresh)">刷新</button>
        <button v-if="allowed" class="primary" :disabled="busy" @click="edit()">新增{{ title }}</button>
      </div>
    </div>
    <p v-if="!panel && error" role="alert">{{ error }}</p>
    <p v-if="!panel && status" role="status">{{ status }}</p>
    <p v-if="!directory && busy">正在加载…</p>
    <div v-if="directory" class="data-toolbar">
      <template v-if="sources">
        <b>{{ directory.sources.length }} 个数据源</b><span>{{ directory.bindings.length }} 个登记连接</span>
        <span>只读访问 · 连接凭据由部署方管理</span>
      </template>
      <template v-else-if="access">
        <b>已启用 {{ policyCount }}</b
        ><span>已停用 {{ directory.policies.length - policyCount }}</span>
        <span>生效顺序　初始化账户 → 用户 → 主组织</span>
      </template>
      <template v-else>
        <button
          v-for="(label, code) in { '': '全部', open: '已发布', pending: '待发布' }"
          :key="code"
          :aria-pressed="state === code"
          @click="state = code"
        >
          {{ label }}
        </button>
        <select v-if="directory.sources.length" aria-label="按数据源筛选" v-model="sourceFilter">
          <option value="">全部数据源</option>
          <option v-for="s in directory.sources" :key="s.id" :value="s.id">{{ s.body.name }}</option>
        </select>
        <span>{{ results.length }} 个数据集</span>
      </template>
    </div>
    <section v-if="directory" class="sheet table">
      <table v-if="sources">
        <thead>
          <tr>
            <th>名称</th>
            <th>数据库</th>
            <th>连接引用</th>
            <th>授权视图</th>
            <th>下游数据集</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="s in directory.sources" :key="s.id">
            <td>{{ s.body.name }}</td>
            <td>{{ connection(s.body.binding)?.engine ?? '不可用' }}</td>
            <td>{{ s.body.binding }}</td>
            <td>{{ connection(s.body.binding)?.views.join('、') }}</td>
            <td>{{ usedBy(s.id)?.join('、') || '暂无引用' }}</td>
            <td>
              <button @click="edit(s)">{{ s.id === 'ledger' ? '检查' : '编辑' }}</button
              ><button v-if="s.id !== 'ledger'" @click="remove(s)">删除</button>
            </td>
          </tr>
        </tbody>
      </table>
      <table v-else-if="access">
        <thead>
          <tr>
            <th>对象</th>
            <th>区域</th>
            <th>渠道</th>
            <th>指标</th>
            <th>状态</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="p in directory.policies" :key="p.id">
            <td>{{ p.body.subject === 'USER' ? '用户' : '主组织' }} · {{ p.body.member }}</td>
            <td>{{ p.body.regions.join('、') }}</td>
            <td>{{ p.body.channels.join('、') }}</td>
            <td>{{ p.body.metrics.map((m) => labels[m]).join('、') }}</td>
            <td>{{ p.body.enabled ? '已启用' : '已停用' }}</td>
            <td><button @click="edit(p)">编辑</button></td>
          </tr>
        </tbody>
      </table>
      <table v-else>
        <thead>
          <tr>
            <th>数据集</th>
            <th>来源视图</th>
            <th>字段</th>
            <th>版本</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="d in results" :key="d.id" :class="{ picked: detail?.id === d.id }">
            <td>
              <button v-if="d.body.published" :aria-pressed="detail?.id === d.id" @click="active = d.id">
                {{ d.body.published.name }}</button
              ><template v-else>{{ d.body.draft?.name }}</template>
            </td>
            <td>{{ (d.body.published ?? d.body.draft)?.view }}</td>
            <td>{{ (d.body.published ?? d.body.draft)?.fields.length }}</td>
            <td>
              {{ d.body.version ? '已发布 v' + d.body.version : '草稿'
              }}<span v-if="d.body.version && hasChanges(d)"> · 有修改</span>
            </td>
            <td>
              <button v-if="d.body.version && directory.canPreview" @click="show(d)">预览</button>
              <button v-if="d.id !== 'sales' && directory.canManage" @click="edit(d)">编辑</button>
              <button v-if="!d.body.version" @click="remove(d)">删除</button>
            </td>
          </tr>
        </tbody>
      </table>
      <p v-if="access && !directory.policies.length" class="empty">暂无扩展授权。初始化账户由部署配置维护。</p>
      <p v-if="!sources && !access && !results.length" class="empty">暂无匹配的数据集</p>
    </section>
    <DatasetInspector
      v-if="directory && !sources && !access && detail && !busy"
      :key="detail.id + detail.revision"
      :directory="directory"
      :library="library"
      :item="detail"
      @metrics="emit('metrics', $event)"
      @revoked="revoked"
    />
    <div v-if="panel && directory" class="shade" @click.self="!busy && close()" @keydown.esc="!busy && close()">
      <form class="editor" role="dialog" aria-modal="true" :aria-label="panel" @submit.prevent>
        <div class="line">
          <h2>{{ panel }}</h2>
          <button type="button" :disabled="busy" @click="close()">关闭</button>
        </div>
        <p v-if="error" role="alert">{{ error }}</p>
        <p v-if="status" role="status">{{ status }}</p>
        <div v-if="preview" class="table">
          <table>
            <thead>
              <tr>
                <th v-for="f in preview.fields" :key="f.key">{{ f.name }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, i) in preview.rows" :key="i">
                <td v-for="f in preview.fields" :key="f.key">{{ row[f.key] ?? '—' }}</td>
              </tr>
            </tbody>
          </table>
          <p v-if="!preview.rows.length">没有符合权限的记录</p>
        </div>
        <fieldset v-else :disabled="busy">
          <label v-if="!access">名称<input v-model="name" maxlength="64" :disabled="id === 'ledger'" /></label>
          <template v-if="sources">
            <label
              >服务器连接<select v-model="binding" :disabled="id === 'ledger'" @change="status = ''">
                <option v-for="b in directory.bindings" :key="b.key" :value="b.key">
                  {{ b.engine }} · {{ b.key }}
                </option>
              </select></label
            >
            <p>授权视图 · {{ connection(binding)?.views.join('、') }}</p>
            <div class="actions">
              <button @click="save('test')">测试连接</button
              ><button v-if="id !== 'ledger'" class="primary" @click="save('source')">保存数据源</button>
            </div>
          </template>
          <template v-else-if="access && policy">
            <label
              >授权对象<select v-model="policy.subject" :disabled="!!id">
                <option value="USER">用户</option>
                <option value="ORG">主组织</option>
              </select></label
            >
            <label
              >StaffOS 编号<input type="number" v-model.number="policy.member" min="1" :disabled="!!id"
            /></label>
            <label><input type="checkbox" v-model="policy.enabled" />启用访问（停用将清空已选范围）</label>
            <template v-if="policy.enabled">
              <div class="checks" v-for="(caption, key) in columns" :key="key">
                <strong>{{ caption }}</strong
                ><label v-for="v in directory.limits[key]" :key="v"
                  ><input type="checkbox" v-model="policy[key]" :value="v" />{{ labels[v] ?? v }}</label
                >
              </div>
              <div class="checks">
                <strong>额外授权明细</strong>
                <label v-for="d in candidates" :key="d.id"
                  ><input v-model="policy.datasets" type="checkbox" :value="d.id + '@' + d.body.version" />{{
                    d.body.published?.name
                  }}
                  v{{ d.body.version }}</label
                >
                <p>明细预览还需全部金额指标、两个分组权限及平台预览许可。</p>
              </div>
            </template>
            <div class="actions">
              <p v-if="badPolicy" role="alert">每个授权范围至少选择一项。</p>
              <button :disabled="!!badPolicy" class="primary" @click="save('policy')">保存授权</button>
            </div>
          </template>
          <template v-else>
            <label
              >数据源<select
                v-model="source"
                @change="changeSource"
              >
                <option v-for="s in directory.sources" :key="s.id" :value="s.id">{{ s.body.name }}</option>
              </select></label
            >
            <label
              >视图<select v-model="view" @change="inspect()">
                <option v-for="v in views" :key="v">{{ v }}</option>
              </select></label
            >
            <div class="checks">
              <input v-model="schemaFilter" type="search" placeholder="搜索业务名称或物理字段" /><span
                >选用 {{ selected.length }} / {{ fields.length }} 个字段</span
              >
            </div>
            <div class="table">
              <table>
                <thead>
                  <tr>
                    <th>字段</th>
                    <th>业务名称</th>
                    <th>角色</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="f in fieldRows" :key="f.key">
                    <td>
                      <label><input type="checkbox" v-model="selected" :value="f.key" />{{ f.key }}</label>
                      <p>{{ f.type }}</p>
                    </td>
                    <td><input :aria-label="f.key + ' 的名称'" v-model="f.name" maxlength="64" /></td>
                    <td>
                      <select :aria-label="f.key + ' 的角色'" v-model="f.role">
                        <option v-for="(v, k) in roles" :key="k" :value="k">{{ v }}</option>
                      </select>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <div class="review">
              <b>发布前核对 · {{ changes.length }} 项变化</b>
              <ul>
                <li v-for="(change, i) in changes" :key="i">{{ change }}</li>
              </ul>
              <p v-if="editing?.body.version">
                新版本将使旧版授权和指标失效。当前可见的关联指标：{{
                  library ? affected?.metrics.map((m) => m.spec.name).join('、') || '无' : '未获查看权限'
                }}。扩展授权：{{ directory.canAuthorize ? affected?.policies.length : '未获查看权限' }}。
              </p>
            </div>
            <div class="actions">
              <button @click="save('save')">保存草稿</button
              ><button class="primary" @click="save('publish')">发布数据集</button>
            </div>
          </template>
        </fieldset>
      </form>
    </div>
  </main>
</template>
