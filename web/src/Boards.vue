<script setup lang="ts">
import { ref, computed, onBeforeUnmount } from 'vue'
import { api, ApiError, type Catalog } from './sales'
import { executable, key, fmt, type Library, type Result, type Query } from './metrics'
import type { Directory, Asset } from './data'
import FreeCanvas from './FreeCanvas.vue'
import { arrange, place, vacancy, type Box, charts, type Boards, type Board } from './boards'
import Visual from './Visual.vue'
import Pivot from './Pivot.vue'
import SourceVerification from './SourceVerification.vue'
import MetricResult from './MetricResult.vue'

const emit = defineEmits<{ study: [q: Query,batch?:string|null]; report: [q: Query,cycle?:string,batch?:string|null] }>()
const props = defineProps<{ catalog: Catalog; initial: string }>()
const list = ref<Boards>()
const library = ref<Library>()
const data = ref<Directory>()
const active = ref<Asset<Board>>()
const results = ref<Result[]>([])
const editor = ref<Board>()
const selected = ref(0)
const isNew = ref(false)
const busy = ref(false)
const error = ref('')
const region = ref('')
const channel = ref('')
const large = ref(false)
function escape(e: KeyboardEvent) {
  if (e.key === 'Escape') large.value = false
}
window.addEventListener('keydown', escape)
onBeforeUnmount(() => window.removeEventListener('keydown', escape))
const tile = computed(() => editor.value?.tiles[selected.value])
const metrics = computed(() => executable(library.value,editor.value?.tiles.map(t=>t.metric)??[]))
const fields = computed(() => {
  const m = metrics.value.find((r) => key(r) === tile.value?.metric)
  return data.value?.modelDefinitions[m?.spec.dataset + '@' + m?.spec.version]?.fields ?? []
})
const dims = computed(() => fields.value.filter((f) => ['DIMENSION', 'TIME'].includes(f.role)))
const times = computed(() => fields.value.filter((f) => f.role === 'TIME'))
const isExample = computed(() => !list.value?.editable.includes(active.value?.id ?? ''))
async function perform(job: () => Promise<void>) {
  if (busy.value) return
  error.value = ''
  busy.value = true
  try {
    await job()
  } catch (e) {
    if (e instanceof ApiError && [401, 403].includes(e.status)) {
      list.value = active.value = editor.value = library.value = data.value = undefined
      results.value = []
    }
    error.value =
      e instanceof ApiError && e.status === 400
        ? '请核对分组、筛选、名称和时间设置。联动条件不得覆盖组件固定筛选。'
        : e instanceof ApiError
          ? e.message
          : '请求未完成'
  } finally {
    busy.value = false
  }
}
async function load(id?: string) {
  const [items, lib, dir] = await Promise.all([
    api<Boards>('boards'),
    api<Library>('metrics'),
    api<Directory>('data'),
  ])
  list.value = items
  library.value = lib
  data.value = dir
  active.value = id ? items.boards.find((a) => a.id === id) : items.boards[0]
  if (id && !active.value) throw new ApiError(403)
  results.value = []
  if (active.value) await render()
}
async function render(drill?: number, dimension?: string) {
  const a = active.value!
  results.value = []
  const filters = {
    ...(region.value ? { region: region.value } : {}),
    ...(channel.value ? { channel: channel.value } : {}),
  }
  results.value = await api<Result[]>('boards/render', {
    id: a.id,
    revision: a.revision,
    filters,
    drill,
    dimension,
  })
}
function open(id: string) {
  if (busy.value) return
  region.value = channel.value = ''
  active.value = list.value!.boards.find((a) => a.id === id)!
  perform(() => render())
}
function select(index: number, labels: (string | null)[]) {
  const g = results.value[index].query.groups[0]
  if (!labels[0] || busy.value || !['region', 'channel'].includes(g)) return
  if (g === 'region') region.value = labels[0]
  else channel.value = labels[0]
  perform(() => render(index, g === 'region' ? 'channel' : 'region'))
}
function edit(fresh: boolean, copy = false) {
  error.value = ''
  isNew.value = fresh || copy
  selected.value = 0
  editor.value = fresh ? { title: '未命名仪表板', tiles: [] } : JSON.parse(JSON.stringify(active.value!.body))
  if (copy) editor.value!.title += ' · 副本'
  if (fresh) add()
}
const free=computed(()=>!!editor.value?.tiles[0]?.box)
function layout(boxes:Box[]){
  editor.value?.tiles.forEach((tile,i)=>tile.box=boxes[i]??null)
}
function toggleLayout(){
  layout(free.value?[]:arrange(editor.value!.tiles))
}
function add() {
  const r = metrics.value[0]
  if (!r || editor.value!.tiles.length >= 8) return
  const box=free.value?vacancy(editor.value!.tiles.map(t=>t.box!)):null
  if(free.value&&!box){error.value='没有连续空位，请缩小组件后再添加。';return}
  editor.value!.tiles.push({
    box,
    title: r.spec.name,
    metric: key(r),
    chart: 'BAR',
    groups: [],
    window: 'WEEK',
    time: null,
    compare: 'PREVIOUS',
    wide: false,
  })
  selected.value = editor.value!.tiles.length - 1
  changeMetric()
}
function groupLabel(result: Result) {
  const schema = data.value?.modelDefinitions[result.metric.spec.dataset + '@' + result.metric.spec.version]?.fields
  return result.query.groups.map((g) => schema?.find((f) => f.key === g)?.name ?? g).join(' / ') || '合计'
}
function useMetric(id: string) {
  if (!tile.value) return
  tile.value.metric = id
  changeMetric()
}
function windowChanged() {
  const t = tile.value!
  t.time = t.window === 'ALL' ? null : (times.value[0]?.key ?? null)
  t.compare = t.time ? 'PREVIOUS' : 'NONE'
  const fixed = t.window === 'FIXED'
  const end = library.value!.end
  const begin = new Date(end)
  begin.setUTCDate(begin.getUTCDate() - 7)
  t.bounds = {
    filters: t.bounds?.filters ?? {},
    start: fixed ? begin.toISOString().slice(0, 10) : null,
    end: fixed ? end : null,
  }
}
function changeMetric() {
  const t = tile.value!
  t.bounds = null
  t.title = metrics.value.find((r) => key(r) === t.metric)!.spec.name
  t.time = times.value[0]?.key ?? null
  t.window = t.time ? 'WEEK' : 'ALL'
  t.compare = t.time ? 'PREVIOUS' : 'NONE'
  t.groups = dims.value
    .filter((f) => f.role === 'DIMENSION')
    .slice(0, 1)
    .map((f) => f.key)
  if (!t.groups.length) t.chart = 'NUMBER'
  changeChart()
}
function changeChart() {
  const t = tile.value!
  const count = t.chart === 'NUMBER' ? 0 : t.chart === 'PIVOT' ? 2 : 1
  t.groups = [...new Set([...t.groups, ...dims.value.map((f) => f.key)])].slice(0, count)
  t.wide = ['TABLE', 'PIVOT'].includes(t.chart)
}
function drop(e: DragEvent, index: number) {
  const value = e.dataTransfer?.getData('text/plain')
  if (!value || !tile.value) return
  if (index >= 0 && dims.value.some((f) => f.key === value)) tile.value.groups[index] = value
  else if (metrics.value.some((r) => key(r) === value)) {
    tile.value.metric = value
    changeMetric()
  }
}
function cancelEdit() {
  editor.value = undefined
  error.value = ''
}
function removeTile(i: number) {
  editor.value!.tiles.splice(i, 1)
  selected.value = 0
}
function move(i: number, offset: number) {
  const tiles = editor.value!.tiles
  tiles.splice(i + offset, 0, tiles.splice(i, 1)[0])
  selected.value = i + offset
}
function save() {
  perform(async () => {
    const asset = await api<Asset<Board>>('boards/save', {
      id: isNew.value ? undefined : active.value?.id,
      revision: isNew.value ? 0 : active.value?.revision,
      board: editor.value,
    })
    editor.value = undefined
    region.value = channel.value = ''
    await load(asset.id)
  })
}
perform(() => load(props.initial))
</script>

<template>
  <main class="center wrap studio" :class="{ large }" :aria-busy="busy">
    <div class="head">
      <div>
        <h1>{{ editor ? '设计仪表板' : (active?.body.title ?? '仪表板') }}</h1>
        <p>
          {{
            editor ? '拖动指标和字段到对应位置，也可以用下拉框选择。' : '点击区域或渠道图形可联动筛选并切换分组。'
          }}
        </p>
      </div>
      <div v-if="!editor" class="controls">
        <select
          v-if="active"
          :value="active.id"
          aria-label="切换仪表板"
          @change="open(($event.target as HTMLSelectElement).value)"
          :disabled="busy"
        >
          <option v-for="a in list?.boards" :key="a.id" :value="a.id">{{ a.body.title }}</option>
        </select>
        <button v-if="active" @click="large = !large">{{ large ? '退出大屏' : '大屏' }}</button>
        <template v-if="list?.edit && metrics.length && !large">
          <button v-if="active" :disabled="busy" @click="edit(false, isExample)">
            {{ isExample ? '复制设计' : '编辑设计' }}
          </button>
          <button class="primary" :disabled="busy" @click="edit(true)">新建仪表板</button>
        </template>
      </div>
      <div v-else class="controls">
        <button :disabled="busy || !editor.tiles.length" @click="toggleLayout">{{free?'切回常规布局':'自由画布'}}</button>
        <button :disabled="busy" @click="cancelEdit">取消</button>
        <button class="primary" :disabled="busy || !editor.tiles.length" @click="save">保存仪表板</button>
      </div>
    </div>
    <p v-if="error" role="alert">
      {{ error }} <button v-if="!list" @click="perform(() => load())">重新加载</button>
    </p>
    <p v-if="busy" role="status">正在校验并查询指标…</p>
    <FreeCanvas :group-label="groupLabel" v-if="editor && free" :board="editor" :selected="selected" :preview="catalog.actions.includes('board:preview')" @select="selected=$event" @layout="layout" />
    <section v-if="editor" class="design">
      <div class="sheet config">
        <label>仪表板名称<input v-model="editor.title" maxlength="64" /></label>
        <h3>组件</h3>
        <div v-for="(t, i) in editor.tiles" :key="i" class="tool">
          <button :aria-pressed="i === selected" @click="selected = i">{{ i + 1 }} · {{ t.title }}</button>
          <button aria-label="上移" :disabled="i === 0" @click="move(i, -1)">↑</button>
          <button aria-label="下移" :disabled="i === editor.tiles.length - 1" @click="move(i, 1)">↓</button>
          <button aria-label="移除" @click="removeTile(i)">×</button>
        </div>
        <button :disabled="editor.tiles.length >= 8" @click="add">添加组件</button>
        <h3>可用指标</h3>
        <div class="chips">
          <button
            v-for="r in metrics"
            :key="key(r)"
            draggable="true"
            @dragstart="$event.dataTransfer?.setData('text/plain', key(r))"
            @click="useMetric(key(r))"
            :disabled="!tile"
          >
            {{ r.spec.name }}<template v-if="library?.retained?.some(old=>key(old)===key(r))"> · 保留 v{{r.version}}</template>
          </button>
        </div>
        <h3>可用维度</h3>
        <div class="chips">
          <span
            v-for="f in dims"
            :key="f.key"
            draggable="true"
            @dragstart="$event.dataTransfer?.setData('text/plain', f.key)"
            >{{ f.name }}</span
          >
        </div>
      </div>
      <fieldset v-if="tile" class="sheet config" :disabled="busy">
        <h2>组件 {{ selected + 1 }}</h2>
        <label>标题<input v-model="tile.title" maxlength="64" /></label>
        <label class="drop" @dragover.prevent @drop.prevent="drop($event, -1)"
          >指标
          <select v-model="tile.metric" @change="changeMetric">
            <option v-for="r in metrics" :key="key(r)" :value="key(r)">{{ r.spec.name }} v{{ r.version }}</option>
          </select>
        </label>
        <label
          >展示方式<select v-model="tile.chart" @change="changeChart">
            <option v-for="(v, k) in charts" :key="k" :value="k" :disabled="k === 'PIVOT' && dims.length < 2">
              {{ v }}
            </option>
          </select></label
        >
        <label
          v-for="(_, i) in tile.groups"
          :key="i"
          class="drop"
          @dragover.prevent
          @drop.prevent="drop($event, i)"
        >
          {{ tile.chart === 'PIVOT' ? (i ? '列维度' : '行维度') : '分组' }}
          <select v-model="tile.groups[i]">
            <option v-for="f in dims" :key="f.key" :value="f.key">{{ f.name }}</option>
          </select>
        </label>
        <label
          >日期范围<select v-model="tile.window" @change="windowChanged">
            <option value="FIXED" :disabled="!times.length">固定日期</option>
            <option value="WEEK" :disabled="!times.length">上周</option>
            <option value="MONTH" :disabled="!times.length">上月</option>
            <option value="ALL">全部可用日期</option>
          </select></label
        >
        <div v-if="tile.bounds">
          <template v-if="tile.window === 'FIXED'">
            <label>开始日期<input type="date" v-model="tile.bounds.start" /></label
            ><label>截止日（不含）<input type="date" v-model="tile.bounds.end" /></label>
          </template>
          <div class="controls" v-if="Object.keys(tile.bounds.filters).length">
            <b>固定筛选</b>
            <button v-for="(v, k) in tile.bounds.filters" :key="k" @click="delete tile.bounds.filters[k]">
              {{ fields.find((f) => f.key === k)?.name ?? k }} · {{ v }} ×
            </button>
          </div>
        </div>
        <template v-if="tile.window !== 'ALL'">
          <label
            >时间字段<select v-model="tile.time">
              <option v-for="f in times" :key="f.key" :value="f.key">{{ f.name }}</option>
            </select></label
          >
          <label
            >比较方式<select v-model="tile.compare">
              <option value="NONE">不比较</option>
              <option value="PREVIOUS">环比</option>
              <option value="YEAR">同比</option>
            </select></label
          >
        </template>
        <label v-if="!free"
          >布局<select v-model="tile.wide">
            <option :value="true">整行</option>
            <option :value="false">半行</option>
          </select></label
        >
      </fieldset>
    </section>
    <template v-else-if="active">
      <div class="controls link">
        <label
          >区域<select v-model="region" :disabled="busy" @change="perform(() => render())">
            <option value="">全部</option>
            <option v-for="v in catalog.regions" :key="v">{{ v }}</option>
          </select></label
        >
        <label
          >渠道<select v-model="channel" :disabled="busy" @change="perform(() => render())">
            <option value="">全部</option>
            <option v-for="v in catalog.channels" :key="v">{{ v }}</option>
          </select></label
        >
        <button :disabled="busy" @click="open(active.id)">清除联动</button>
      </div>
      <div class="canvas" :class="{positioned:active.body.tiles[0]?.box}">
        <article
          class="sheet widget"
          v-for="(r, i) in results"
          :key="i"
          :class="{ wide: active.body.tiles[i]?.wide && !active.body.tiles[i]?.box }"
          :style="place(active.body.tiles[i]?.box)"
        >
          <div class="line">
            <h2>{{ active.body.tiles[i].title }}</h2>
            <div class="controls" v-if="!large">
              <SourceVerification :result="r" />
              <button v-if="catalog.studies" @click="emit('study', r.query,r.batch)">深入分析</button>
              <button v-if="catalog.reports" @click="emit('report', r.query,'',r.batch)">生成报告</button>
            </div>
          </div>
          <p v-if="active.body.tiles[i].box?.note" class="caption">{{active.body.tiles[i].box?.note}}</p>
          <p v-if="Object.keys(r.query.filters).length">
            生效筛选 · {{ Object.values(r.query.filters).join(' / ') }}
          </p>
          <p>{{ r.metric.spec.name }} v{{ r.metric.version }} · {{ r.metric.spec.unit }} · {{ groupLabel(r) }}</p>
          <strong v-if="active.body.tiles[i].chart === 'NUMBER'" class="number">{{
            fmt(r.total.value, r.metric.spec.unit)
          }}</strong>
          <p v-else-if="!r.rows.length" class="empty">当前条件无数据</p>
          <Pivot v-else-if="active.body.tiles[i].chart === 'PIVOT'" :result="r" :label="groupLabel(r)" />
          <MetricResult
            v-else-if="
              active.body.tiles[i].chart === 'TABLE' ||
              (active.body.tiles[i].chart === 'PIE' && r.rows.some((row) => (row.value ?? 0) < 0))
            "
            :result="r"
          />
          <Visual v-else :result="r" :kind="active.body.tiles[i].chart" @select="select(i, $event)" />
          <p class="foot">
            {{ r.batch || '实时视图' }} · {{ r.query.start ?? '全部日期' }}
            {{ r.query.end ? '至 ' + r.query.end + '（不含）' : '' }}
          </p>
        </article>
      </div>
    </template>
    <p v-else-if="list && !busy">没有可查看的仪表板，请先确认数据集与指标授权。</p>
  </main>
</template>

<style scoped>
.large {
  position: fixed;
  inset: 0;
  overflow: auto;
  z-index: 50;
  background: #f4f6f3;
  max-width: none !important;
}
.dark .large {
  background: #121914;
}
.link {
  margin: 0 0 20px;
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
}
.link select {
  margin-left: 10px;
}
.canvas,
.design {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
}
.design {
  grid-template-columns: minmax(260px, 2fr) minmax(300px, 3fr);
  align-items: start;
}
.widget,
.config {
  padding: 20px;
  min-width: 0;
}
.widget p {
  font-size: 12px;
  margin: 8px 0;
  opacity: 0.8;
}
.widget .foot {
  padding: 12px 0 0;
  margin-bottom: 0;
}
.wide {
  grid-column: 1/-1;
}
.number {
  display: block;
  font-size: clamp(24px, 3vw, 48px);
  padding: 60px 0;
  font-variant-numeric: tabular-nums;
}
.config {
  display: grid;
  gap: 14px;
}
.config label {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.config input,
.config select {
  width: 64%;
  min-width: 100px;
}
.config h3 {
  margin: 8px 0 0;
  font-size: 14px;
}
.chips,
.tool {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.chips button,
.chips span,
.tool button {
  padding: 6px 9px;
  font-size: 13px;
}
.chips [draggable] {
  cursor: grab;
}
.chips span,
.tool [aria-pressed='true'] {
  background: #e6f2ea;
  border-radius: 6px;
  color: #184e36;
}
.tool button:first-child {
  flex: 1;
  text-align: left;
}
.drop {
  border: 1px dashed #89ac9b;
  border-radius: 8px;
  padding: 12px;
}
.caption{color:var(--accent);overflow-wrap:anywhere}
.positioned .widget{border-top:3px solid var(--accent)}
@media (min-width:1051px){
.canvas.positioned{grid-template-columns:repeat(24,minmax(0,1fr));grid-auto-rows:20px;gap:0}
.positioned .widget{margin:6px;overflow:auto;display:flex;flex-direction:column;min-height:0;padding:14px}
.positioned .widget :deep(.visual){flex:1;height:auto;min-height:130px}
.positioned .widget .line{flex-wrap:wrap}
.positioned .widget :deep(.table){flex-shrink:0}
}
@media (max-width:1050px){
.positioned .widget{grid-column:auto!important;grid-row:auto!important}
}
@media (max-width: 1050px) {
  .canvas,
  .design {
    grid-template-columns: minmax(0, 1fr);
  }
  .large {
    padding: 0 14px !important;
  }
}
</style>
