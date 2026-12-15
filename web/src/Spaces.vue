<script setup lang="ts">
import { computed, ref } from 'vue'
import { api, ApiError } from './sales'
import type { Asset } from './data'
import type { Board } from './boards'
type Work = Asset<Board>
interface Link {
  board: string
  revision: number
  status: 'APPROVED' | 'PENDING' | 'REJECTED'
  reviewer: number
  note: string
}
interface Project {
  name: string
  members: number[]
  reviewers: number[]
  links: Link[]
}
interface Directory {
  user: number
  projects: Asset<Project>[]
  personal: Work[]
  shared: Work[]
  pending: Work[]
  favorites: string[]
  trash: string[]
  manage: boolean
  approve: boolean
  organize: boolean
}
const emit = defineEmits<{ open: [id: string] }>()
const states = { APPROVED: '已批准', PENDING: '待复核', REJECTED: '已退回' }
const tabs = { personal: '个人作品', shared: '项目分享', favorites: '我的收藏', trash: '回收站' }
const tab = ref<keyof typeof tabs>('personal')
const info = ref<Directory>()
const current = ref('')
const name = ref('')
const members = ref('')
const reviewers = ref('')
const editing = ref(false)
const creating = ref(false)
const busy = ref(false)
const error = ref('')
const note = ref<Record<string, string>>({})
const versions = ref<Work[]>([])
const project = computed(() => info.value?.projects.find((p) => p.id === current.value))
const owner = computed(() => !!project.value && project.value.owner === info.value?.user)
const search = ref('')
const visible = computed(() =>
  rows.value.filter((w) =>
    [w.body.title, String(w.owner), ...w.body.tiles.map((t) => t.title + ' ' + t.metric)]
      .join(' ')
      .toLowerCase()
      .includes(search.value.trim().toLowerCase()),
  ),
)
function chooseTab(value: keyof typeof tabs) {
  tab.value = value
  search.value = ''
  versions.value = []
}
function differences(a: Work, b: Work) {
  const diff: string[] = []
  if (a.body.title !== b.body.title) diff.push('名称变更为「' + b.body.title + '」')
  for (let i = 0; i < Math.max(a.body.tiles.length, b.body.tiles.length); i++) {
    const before = a.body.tiles[i]
    const after = b.body.tiles[i]
    if (!before) diff.push('新增 ' + after.title)
    else if (!after) diff.push('移除 ' + before.title)
    else {
      const keys: Record<string, string> = {
        title: '标题',
        metric: '指标版本',
        chart: '图表',
        groups: '分组',
        window: '时间范围',
        time: '时间字段',
        compare: '对比',
        bounds: '日期与筛选',
        wide: '布局',
        box: '画布位置、样式或说明',
      }
      const changed = (Object.keys(keys) as (keyof typeof before)[]).filter(
        (k) => JSON.stringify(before[k]) !== JSON.stringify(after[k]),
      )
      if (changed.length) diff.push('第 ' + (i + 1) + ' 项 · ' + changed.map((k) => keys[k]).join('、'))
    }
  }
  return diff.join('；') || '组件内容一致'
}
const rows = computed(() => {
  const d = info.value
  if (!d) return []
  const live = d.personal.filter((w) => !d.trash.includes(w.id))
  if (tab.value === 'personal') return live
  if (tab.value === 'trash') return d.personal.filter((w) => d.trash.includes(w.id))
  if (tab.value === 'favorites') return [...live, ...d.shared].filter((w) => d.favorites.includes(w.id))
  return d.shared
})
const linkWork = (l: Link) =>
  [...(info.value?.personal ?? []), ...(info.value?.shared ?? []), ...(info.value?.pending ?? [])].find(
    (w) => w.id === l.board && w.revision === l.revision,
  )
async function refresh() {
  info.value = await api<Directory>('spaces')
  if (!project.value) current.value = info.value.projects[0]?.id ?? ''
}
async function perform(fn: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await fn()
  } catch (e) {
    if (e instanceof ApiError && [401, 403].includes(e.status)) {
      info.value = undefined
      versions.value = []
      editing.value = false
    }
    error.value =
      e instanceof ApiError && e.status === 409
        ? '作品或项目已变更，请刷新并重新选择版本。'
        : e instanceof ApiError && e.status === 400
          ? '请核对编号、复核人和项目名称。成员与复核人不能重复。'
          : e instanceof ApiError
            ? e.message
            : '加载失败'
  } finally {
    busy.value = false
  }
}
function edit(create: boolean) {
  creating.value = create
  const p = create ? null : project.value?.body
  name.value = p?.name ?? ''
  members.value = p?.members.join(',') ?? ''
  reviewers.value = p?.reviewers.join(',') ?? ''
  editing.value = true
}
function ids(value: string) {
  const users = value
    .split(/[,，\s]+/)
    .filter(Boolean)
    .map(Number)
  if (users.some((u) => !Number.isSafeInteger(u) || u < 1)) throw new ApiError(400)
  return users
}
function change(action: string, board?: string, version?: number) {
  perform(async () => {
    const p = action === 'save' && creating.value ? null : project.value
    const result = await api<Asset<Project>>('spaces/change', {
      id: p?.id,
      revision: p?.revision ?? 0,
      action,
      board,
      version,
      ...(action === 'save'
        ? { name: name.value.trim(), members: ids(members.value), reviewers: ids(reviewers.value) }
        : {}),
    })
    editing.value = false
    current.value = result.id
    await refresh()
  })
}
function decide(l: Link, approve: boolean) {
  perform(async () => {
    const p = project.value!
    await api('spaces/review', {
      id: p.id,
      revision: p.revision,
      board: l.board,
      approve,
      note: note.value[l.board],
    })
    note.value = {}
    await refresh()
  })
}
function organize(w: Work, action: string, version?: number) {
  if (action === 'trash' && !window.confirm('移入回收站将撤销此前的分享，确认继续？')) return
  perform(async () => {
    const result = await api<Work[]>('works', { id: w.id, revision: w.revision, action, version })
    versions.value = action === 'history' ? result : []
    await refresh()
  })
}
perform(refresh)
</script>
<template>
  <main class="center wrap" :aria-busy="busy">
    <div class="head">
      <div>
        <h1>项目空间</h1>
        <p>分享固定版本的仪表板，成员按自己的数据范围查看。</p>
      </div>
      <div class="controls">
        <button :disabled="busy" @click="perform(refresh)">刷新</button>
        <button v-if="info?.manage" class="primary" @click="edit(true)">新建项目</button>
      </div>
    </div>
    <p v-if="error && !editing" role="alert">{{ error }}</p>
    <template v-if="info">
      <section class="sheet projects">
        <div class="line">
          <select v-if="project" v-model="current" aria-label="当前项目">
            <option v-for="p in info.projects" :key="p.id" :value="p.id">{{ p.body.name }}</option>
          </select>
          <p v-else>暂无项目。可先在仪表板中复制设计，保存个人作品。</p>
          <button v-if="owner && info.manage" @click="edit(false)">项目成员</button>
        </div>
        <template v-if="project">
          <p>
            负责人 {{ project.owner }} · {{ owner ? '选择下方个人作品发起分享。' : '分享需复核通过后才能查看。' }}
          </p>
          <article v-for="l in project.body.links" :key="l.board" class="item">
            <div>
              <b>{{ linkWork(l)?.body.title ?? '当前版本不可用' }} v{{ l.revision }}</b> · {{ states[l.status] }}
              {{ l.note }}
              <p v-if="linkWork(l)">
                {{
                  linkWork(l)
                    ?.body.tiles.map((t) => t.title + ' (' + t.metric + ')')
                    .join('、')
                }}
              </p>
            </div>
            <button v-if="owner && info.manage" @click="change('revoke', l.board)">撤回分享</button>
            <template
              v-else-if="l.status === 'PENDING' && info.approve && project.body.reviewers.includes(info.user)"
            >
              <input v-model="note[l.board]" placeholder="填写复核意见" maxlength="240" />
              <button @click="decide(l, false)">退回</button
              ><button :disabled="!linkWork(l)" @click="decide(l, true)">批准分享</button>
            </template>
            <button v-else-if="l.status === 'APPROVED' && linkWork(l)" @click="emit('open', l.board)">
              查看仪表板
            </button>
          </article>
        </template>
      </section>
      <nav class="controls" aria-label="作品分类">
        <button v-for="(v, k) in tabs" :key="k" :aria-pressed="tab === k" @click="chooseTab(k)">{{ v }}</button
        ><input aria-label="查找作品" type="search" placeholder="查找作品、指标或作者" v-model="search" />
      </nav>
      <section class="sheet projects">
        <p v-if="!visible.length">暂无{{ tabs[tab] }}</p>
        <article v-for="w in visible" :key="w.id" class="item">
          <div>
            <b>{{ w.body.title }}</b> · v{{ w.revision }}
            <p>{{ w.body.tiles.length }} 个组件 · 作者 {{ w.owner }}</p>
            <details>
              <summary>检查组件范围</summary>
              <p v-for="(tile, index) in w.body.tiles" :key="index">
                {{ tile.title }} · {{ tile.metric }} ·
                {{ tile.bounds?.start ? tile.bounds.start + ' 至 ' + tile.bounds.end + '（不含）' : tile.window }}
                · {{ Object.values(tile.bounds?.filters ?? {}).join(' / ') || '全部授权范围' }}
              </p>
            </details>
          </div>
          <template v-if="tab !== 'trash'">
            <button @click="emit('open', w.id)">打开</button>
            <button v-if="info.organize" @click="organize(w, 'favorite')">
              {{ info.favorites.includes(w.id) ? '取消收藏' : '收藏' }}
            </button>
            <template v-if="w.owner === info.user">
              <button v-if="owner && info.manage" @click="change('submit', w.id, w.revision)">提交分享</button>
              <button v-if="info.organize" @click="organize(w, 'history')">版本记录</button>
              <button v-if="info.organize" @click="organize(w, 'trash')">移入回收站</button>
            </template>
          </template>
          <button v-else-if="info.organize" @click="organize(w, 'recover')">恢复作品</button>
        </article>
      </section>
      <section v-if="versions.length" class="sheet projects">
        <h2>版本记录</h2>
        <div v-for="w in versions" :key="w.revision" class="item">
          <div>
            <b>{{ w.body.title }} v{{ w.revision }}</b>
            <p v-if="w.revision !== versions[0].revision">相对当前版 · {{ differences(versions[0], w) }}</p>
          </div>
          <button v-if="w.revision !== versions[0].revision" @click="organize(versions[0], 'restore', w.revision)">
            恢复为新版本
          </button>
        </div>
      </section>
      <div v-if="editing" class="shade">
        <form class="editor" role="dialog" aria-label="项目成员" @submit.prevent="change('save')">
          <div class="line">
            <h2>{{ creating ? '新建项目' : '项目成员' }}</h2>
            <button type="button" @click="editing = false">关闭</button>
          </div>
          <p v-if="error" role="alert">{{ error }}</p>
          <fieldset :disabled="busy">
            <label>项目名称<input v-model="name" maxlength="64" required /></label>
            <label>成员编号<input v-model="members" placeholder="StaffOS 用户编号，逗号分隔" /></label>
            <label>复核人编号<input v-model="reviewers" placeholder="复核人同时属于项目成员" /></label>
            <p>负责人自动加入。添加成员需重新复核已分享作品，移除成员立即撤销其项目访问。</p>
            <div class="actions"><button class="primary">保存项目</button></div>
          </fieldset>
        </form>
      </div>
    </template>
  </main>
</template>
<style scoped>
.projects {
  padding: 18px 22px;
  margin: 16px 0;
}
.projects p {
  font-size: 13px;
  opacity: 0.8;
  margin: 8px 0;
}
.item {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 12px 0;
  border-top: 1px solid #8a998e36;
}
.item:first-child {
  border-top: none;
}
.item div {
  flex: 1;
  min-width: 175px;
  overflow-wrap: anywhere;
}
.item button {
  font-size: 13px;
}
nav [aria-pressed='true'] {
  background: #21583f;
  color: white;
}
</style>
