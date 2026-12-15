<script setup lang="ts">
import { computed, ref, onBeforeUnmount } from 'vue'
import { api, ApiError } from './sales'
import type { Asset, Directory } from './data'
import {
  combined,
  executable,
  key,
  ops,
  shift,
  type Library,
  type Assessment,
  type Draft,
  type Release,
  type Result,
  type Spec,
  type Query,
} from './metrics'
import SemanticDesigner from './catalog/SemanticDesigner.vue'
import MetricTrial from './catalog/MetricTrial.vue'
import MetricConditions from './catalog/MetricConditions.vue'
import { predicateText, problem } from './catalog/metricFilters'
import MetricAssessment from './catalog/MetricAssessment.vue'
import WorkUpgrades from './catalog/WorkUpgrades.vue'
import MetricVersions from './catalog/MetricVersions.vue'
import FormulaTree from './catalog/FormulaTree.vue'
import MetricLineage from './catalog/MetricLineage.vue'
import SourceVerification from './SourceVerification.vue'
import MetricResult from './MetricResult.vue'

const props = defineProps<{ suggest: boolean; jobs: boolean; dataset: string; studies: boolean }>()
const scopeDataset = ref(props.dataset)
interface Job {
  id: string
  state: string
  elapsedMs: number
  cancellable: boolean
  result: Result | null
}
const job = ref<Job>()
const jobStates: Record<string, string> = {
  QUEUED: '排队中',
  RUNNING: '执行中',
  DONE: '已完成',
  FAILED: '执行失败',
  CANCELLED: '已取消',
  DENIED: '权限或条件不符合要求',
  EXPIRED: '已过期',
  INTERRUPTED: '服务重启，请重试',
}
let active = true
onBeforeUnmount(() => {
  active = false
})
async function background(plan: Query) {
  const id = await api<{ id: string }>('jobs', plan)
  while (active) {
    const state = await api<Job>('jobs/status', id)
    if (!active) return
    job.value = state
    if (!['RUNNING', 'QUEUED'].includes(state.state)) {
      result.value = state.result ?? undefined
      return
    }
    await new Promise((resolve) => setTimeout(resolve, 650))
  }
}
async function cancel() {
  if (!job.value?.cancellable) return
  try {
    job.value = await api<Job>('jobs/cancel', { id: job.value.id })
  } catch {
    error.value = '取消失败，请检查当前任务状态。'
  }
}
const library = ref<Library>()
const directory = ref<Directory>()
const busy = ref(false)
const upgrading = ref(false)
const error = ref('')
const notice = ref('')
const emit = defineEmits<{ study: [plan: Query,batch?:string|null] }>()
const inspected = ref<Release>()
const kind = ref('')
const filter = ref('')
const editor = ref<Spec>()
const original = ref<Asset<Draft>>()
const assessment=ref<InstanceType<typeof MetricAssessment>>()
const inspectedSpec=ref<Assessment>()
const acceptRatio=ref(false)
function checked(report?:Assessment) {
  inspectedSpec.value=report
  acceptRatio.value=false
}
const canApprove=computed(()=>inspectedSpec.value&&!inspectedSpec.value.conflicts.length&&!inspectedSpec.value.equivalent.length
  &&(!inspectedSpec.value.policy.rowRatio||acceptRatio.value)&&note.value.trim())
const aliases = ref('')
const note = ref('')
const selected = ref<Release>()
const group = ref('')
const second = ref('')
const where = ref('')
const condition = ref('')
const time = ref('')
const start = ref('')
const end = ref('')
const compare = ref('NONE')
const result = ref<Result>()
const datasets = computed(() => directory.value?.datasets.filter((a) =>
  directory.value?.modelDefinitions[a.id + '@' + a.body.version]) ?? [])
const fields = (id?: string, version?: number) => directory.value?.modelDefinitions[id + '@' + version]?.fields ?? []
const available = computed(() => fields(editor.value?.dataset, editor.value?.version))
const editorModel = computed({
  get: () => editor.value?.dataset + '@' + editor.value?.version,
  set: (ref) => {
    const item = editor.value!
    const [id, version] = ref.split('@')
    item.dataset = id
    item.version = Number(version)
    item.field = item.filter = item.equalsValue = item.left = item.right = null
    item.conditions = undefined
  },
})
const groups = computed(() =>
  fields(selected.value?.spec.dataset, selected.value?.spec.version).filter((f) => ['DIMENSION', 'TIME'].includes(f.role)),
)
const current = computed(() =>
  (library.value?.current ?? []).filter(
    (r) =>
      (!kind.value || (kind.value === 'derived') === combined(r.spec.op)) &&
      (!scopeDataset.value || r.spec.dataset === scopeDataset.value) &&
      [r.spec.name, r.spec.meaning, ...r.spec.aliases].join(' ').includes(filter.value.trim()),
  ),
)
const choices = computed(() =>
  executable(library.value,[editor.value?.left??'',editor.value?.right??'']).filter((r) => r.spec.dataset === editor.value?.dataset
    && r.spec.version === editor.value?.version && r.code !== original.value?.id),
)
function isolated(){
  clear()
  inspected.value=undefined
  result.value=undefined
  library.value=undefined
  perform(async()=>{
    await load()
    notice.value='版本已隔离，依赖它的作品将停止取数。'
  })
}
function status(a:Asset<Draft>){
  if(a.body.pending)return '待复核'
  const active=a.body.active
  if(!active)return '草稿'
  const ref=key(active)
  if(library.value?.isolated?.[ref])return '已隔离 v'+active.version
  if(library.value?.unavailable?.includes(ref))return '依赖不可用 v'+active.version
  return '已发布 v'+active.version+' · 可修订'
}
const dependency = (k: string | null) =>
  [...(library.value?.current ?? []), ...(library.value?.history ?? [])].find((r) => key(r) === k)?.spec.name ?? k
function formula(s: Spec) {
  const label = (key: string | null) => fields(s.dataset, s.version).find((f) => f.key === key)?.name ?? key
  const filters = predicateText(s, fields(s.dataset, s.version))
  return combined(s.op)
    ? dependency(s.left) + ' ' + ops[s.op] + ' ' + dependency(s.right)
    : ops[s.op] +
        '（' +
        label(s.field) +
        '）' +
        (filters ? ' · ' + filters : '')
}
function resetAccess() {
  upgrading.value = false
  clear()
  selected.value = inspected.value = result.value = undefined
  directory.value = library.value = undefined
  error.value = '口径或权限已变化，请重新进入指标中心。'
}
function clear() {
  checked()
  editor.value = undefined
  original.value = undefined
  note.value = ''
  error.value = notice.value = ''
}
async function perform(job: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try {
    await job()
  } catch (e) {
    const code = e instanceof ApiError ? e.status : 0
    if (code === 401) {
      clear()
      selected.value = undefined
      directory.value = library.value = undefined
    }
    error.value =
      code === 409
        ? '请核对名称、发布版本和可用数据日期。销售库仅覆盖最近两个完整周。'
        : code === 400
          ? '请检查口径、依赖、时间区间和分组。单次查询最多 500 组。'
          : code === 403
            ? '无操作权限，指标提交人不能审核本人提交的版本。'
            : e instanceof ApiError
              ? e.message
              : '请求失败'
  } finally {
    busy.value = false
  }
}
async function load() {
  const [lib, dir] = await Promise.all([api<Library>('metrics'), api<Directory>('data')])
  library.value = lib
  directory.value = dir
}
const designing=ref(false)
function adopt(s:Spec) {
  edit()
  editor.value={...s,unit:s.unit==='待确认'?'':s.unit}
  aliases.value=s.aliases.join('，')
}
function edit(a?: Asset<Draft>) {
  clear()
  original.value = a
  const first = datasets.value[0]
  editor.value = a
    ? JSON.parse(JSON.stringify(a.body.draft))
    : {
        name: '',
        meaning: '',
        unit: '分',
        aliases: [],
        dataset: first.id,
        version: first.body.version,
        op: 'SUM',
        field: fields(first.id, first.body.version).find((f) => f.role === 'MEASURE')?.key ?? null,
        filter: null,
        equalsValue: null,
        left: null,
        right: null,
      }
  aliases.value = editor.value!.aliases.join('，')
}
const candidate=computed<Spec|undefined>(()=>{
  const s=editor.value
  if(!s)return undefined
  return {
    ...s,
    aliases:aliases.value.split(/[,，]/).map(v=>v.trim()).filter(Boolean),
    ...(combined(s.op)
      ? {field:null,filter:null,equalsValue:null,conditions:undefined}
      : {left:null,right:null,equalsValue:s.filter?s.equalsValue:null}),
  }
})
const filterProblem = computed(()=>problem(candidate.value,available.value))
function save(action:string,restore?:number){
  perform(async ()=>{
    const id=original.value?.id,revision=original.value?.revision??0
    if(action==='approve'|| action==='reject'){
      if(action==='approve'&&!canApprove.value)return
      try{
        await api('metrics/review',{id,revision,approve:action==='approve',evidence:note.value.trim(),acknowledgeRatio:acceptRatio.value})
      }catch(e){
        if(e instanceof ApiError&&e.status===409)await assessment.value?.inspect()
        throw e
      }
    }else{
      if(action==='submit'&&!await assessment.value?.beforeSubmit())return
      await api('metrics/edit',{id,revision,action,spec:candidate.value,restore})
    }
    clear()
    await load()
    notice.value='已保存，当前生效版本以发布列表为准。'
  })
}
function scrollToSection(selector:string){
  document.querySelector(selector)?.scrollIntoView({block:'start'})
}
function backToLibrary() {
  clear()
  selected.value = undefined
}
function analyze(r: Release) {
  clear()
  selected.value = r
  result.value = undefined
  group.value = groups.value.find((f) => f.key === 'region')?.key ?? groups.value[0]?.key ?? ''
  where.value = second.value = condition.value = ''
  time.value = groups.value.find((f) => f.role === 'TIME')?.key ?? ''
  end.value = library.value!.end
  start.value = shift(end.value, -7)
  compare.value = time.value ? 'PREVIOUS' : 'NONE'
  run()
}
function run(queued = false) {
  job.value = undefined
  perform(async () => {
    result.value = undefined
    const q: Query = {
      metric: key(selected.value!),
      groups: [group.value, second.value].filter(Boolean),
      filters: where.value ? { [where.value]: condition.value.trim() } : {},
      time: time.value || null,
      start: time.value ? start.value : null,
      end: time.value ? end.value : null,
      compare: time.value ? compare.value : 'NONE',
    }
    if (queued) await background(q)
    else result.value = await api<Result>('explore', q)
  })
}
perform(load)
</script>

<template>
  <main class="center wrap" :aria-busy="busy">
    <div class="head">
      <div>
        <h1>{{ selected?.spec.name ?? '指标中心' }}</h1>
        <p>{{ selected?.spec.meaning ?? '查询已发布指标，按业务名称、同义词或口径搜索。' }}</p>
      </div>
      <div class="controls">
        <button v-if="selected" :disabled="busy" @click="backToLibrary">返回指标列表</button>
        <template v-else
          ><button v-if="scopeDataset" @click="scopeDataset = ''">清除数据集筛选 ×</button
          ><input type="search" placeholder="搜索指标或术语" v-model="filter" />
          <button v-if="library?.explore" :disabled="busy" @click="upgrading=true">我的作品升级</button>
          <button v-if="suggest && library?.edit && datasets.length" @click="designing=!designing">智能语义</button>
          <button v-if="library?.edit && datasets.length" class="primary" @click="edit()">
            新建指标
          </button></template
        >
      </div>
    </div>
    <WorkUpgrades v-if="upgrading && library?.explore" @close="upgrading=false" @revoked="resetAccess"/>
    <SemanticDesigner v-if="!selected && designing && suggest && library?.edit && directory" :models="directory.modelDefinitions" :scope="scopeDataset" @adopt="adopt" @close="designing=false"/>
    <p v-if="error && !editor" role="alert">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="busy">正在加载…</p>
    <template v-if="selected">
      <fieldset class="sheet params" :disabled="busy" @change="result = undefined">
        <label
          >分组<select v-model="group">
            <option value="">仅合计</option>
            <option v-for="f in groups" :key="f.key" :value="f.key">{{ f.name }}</option>
          </select></label
        >
        <label
          >第二维度<select v-model="second">
            <option value="">无</option>
            <option v-for="f in groups" :key="f.key" :value="f.key" :disabled="f.key === group">
              {{ f.name }}
            </option>
          </select></label
        >
        <label
          >筛选字段<select v-model="where">
            <option value="">不限</option>
            <option v-for="f in groups.filter((g) => g.role === 'DIMENSION')" :key="f.key" :value="f.key">
              {{ f.name }}
            </option>
          </select></label
        >
        <label v-if="where">等于<input v-model="condition" /></label>
        <label
          >时间字段<select v-model="time">
            <option value="">不限定</option>
            <option v-for="f in groups.filter((g) => g.role === 'TIME')" :key="f.key" :value="f.key">
              {{ f.name }}
            </option>
          </select></label
        >
        <template v-if="time">
          <label>起始日<input v-model="start" type="date" /></label
          ><label>结束日（不含）<input v-model="end" type="date" /></label>
          <label
            >对比<select v-model="compare">
              <option value="NONE">无</option>
              <option value="PREVIOUS">环比 · 前等长区间</option>
              <option value="YEAR">同比 · 去年同期</option>
            </select></label
          >
        </template>
        <button class="primary" @click="run()">查询</button>
        <button v-if="jobs" @click="run(true)">后台查询</button>
      </fieldset>
      <p role="status" v-if="job">
        任务{{ jobStates[job.state] ?? job.state }} · {{ job.elapsedMs }} ms
        <button v-if="job.cancellable" @click="cancel">取消任务</button>
      </p>
      <button v-if="result && studies" class="primary" @click="emit('study', result.query,result.batch)">进入深度分析</button>
      <SourceVerification v-if="result" :result="result" />
        <MetricResult v-if="result" :result="result" />
    </template>
    <template v-else-if="library">
      <div class="data-toolbar">
        <select aria-label="指标所属数据集" v-model="scopeDataset" @change="inspected = undefined">
          <option value="">全部数据集</option>
          <option v-for="dataset in datasets" :key="dataset.id" :value="dataset.id">
            {{ dataset.body.published?.name }}
          </option>
        </select>
        <button
          v-for="(label, k) in { '': '全部指标', atomic: '基础聚合', derived: '组合计算' }"
          :key="k"
          :aria-pressed="kind === k"
          @click="kind = k"
        >
          {{ label }}
        </button>
        <span>{{ current.length }} 项 · {{ library.drafts.filter((d) => d.body.pending).length }} 待复核</span>
      </div>
      <MetricLineage
        v-if="inspected"
        :metric="inspected"
        :library="library"
        :dataset="directory?.modelDefinitions[inspected.spec.dataset + '@' + inspected.spec.version]"
        @close="inspected = undefined"
        @open="inspected = $event"
      />
      <div class="sheet table glossary">
        <table>
          <thead>
            <tr>
              <th>指标与同义词</th>
              <th>口径</th>
              <th>单位</th>
              <th>版本</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in current" :key="key(r)">
              <td>
                <b>{{ r.spec.name }}</b>
                <p>{{ r.spec.aliases.join('、') }}</p>
              </td>
              <td>
                {{ r.spec.meaning }}
                <p>{{ formula(r.spec) }}</p>
              </td>
              <td>{{ r.spec.unit }}</td>
              <td>v{{ r.version }}</td>
              <td>
                <button @click="inspected = r">依赖关系</button
                ><button v-if="library.explore" :disabled="busy" @click="analyze(r)">分析</button>
              </td>
            </tr>
          </tbody>
        </table>
        <p v-if="!current.length" class="empty">没有匹配的已授权指标</p>
      </div>
      <section v-if="library.drafts.length" class="sheet table drafts">
        <table>
          <thead>
            <tr>
              <th>自定义指标</th>
              <th>提交人</th>
              <th>状态</th>
              <th>复核意见</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="a in library.drafts" :key="a.id">
              <td>{{ a.body.draft.name }}</td>
              <td>{{ a.body.author }}</td>
              <td>
                {{ status(a) }}
              </td>
              <td>{{ a.body.note }}</td>
              <td>
                <button @click="edit(a)">{{ a.body.pending ? '复核' : '版本与编辑' }}</button>
              </td>
            </tr>
          </tbody>
        </table>
      </section>
      <div class="shade" v-if="editor">
        <form class="editor metric-editor" role="dialog" aria-label="指标定义" @submit.prevent>
          <div class="line">
            <h2>指标定义</h2>
            <button :disabled="busy" @click="clear">关闭</button>
          </div>
          <p v-if="error" role="alert">{{ error }}</p>
          <nav aria-label="指标编辑步骤">
            <button type="button" @click="scrollToSection('.metric-editor fieldset')">业务定义</button>
            <button type="button" v-if="!combined(editor.op)" @click="scrollToSection('.metric-editor .metric-filters')">指标筛选</button>
            <button type="button" v-if="editor.conditions && library.trial && library.edit && !original?.body.pending && !combined(editor.op)" @click="scrollToSection('.metric-editor .check')">筛选试算</button>
            <button type="button" v-if="library.edit || library.review" @click="scrollToSection('.metric-editor .diagnosis')">诊断与提交</button>
            <button type="button" v-if="original && library.trial" @click="scrollToSection('.metric-editor .trial')">发布前试算</button>
            <button type="button" v-if="original?.body.active" @click="scrollToSection('.metric-editor .history')">版本与影响</button>
          </nav>
          <fieldset :disabled="busy || original?.body.pending || !library.edit">
            <label>名称<input v-model.trim="editor.name" maxlength="64" /></label>
            <label>同义词<input v-model="aliases" placeholder="用逗号分隔" /></label>
            <label>业务口径<input v-model.trim="editor.meaning" maxlength="500" /></label>
            <label>单位<input v-model.trim="editor.unit" /></label>
            <label
              >数据模型<select v-model="editorModel">
                <option v-for="(def, ref) in directory?.modelDefinitions" :key="ref" :value="ref">
                  {{ def.name }} v{{ ref.split('@').at(-1) }}
                </option>
              </select></label
            >
            <label
              >运算<select v-model="editor.op">
                <option v-for="(v, k) in ops" :key="k" :value="k">{{ v }}</option>
              </select></label
            >
            <template v-if="combined(editor.op)">
              <label v-for="part in ['left', 'right'] as const" :key="part"
                >{{ part === 'left' ? '左指标' : '右指标' }}
                <select v-model="editor[part]">
                  <option v-for="r in choices" :key="key(r)" :value="key(r)">
                    {{ r.spec.name }} v{{ r.version }}
                  </option>
                </select></label
              >
              <FormulaTree :definition="editor" :releases="[...library.current,...library.history]" :editing="original?.id" />
            </template>
            <template v-else>
              <label
                >计算字段<select v-model="editor.field">
                  <option
                    v-for="f in available.filter(
                      (x) => x.role === 'MEASURE' || ['COUNT', 'DISTINCT'].includes(editor!.op),
                    )"
                    :key="f.key"
                    :value="f.key"
                  >
                    {{ f.name }}
                  </option>
                </select></label
              >
              <label v-if="!editor.conditions">
                >限定条件<select v-model="editor.filter" @change="editor.equalsValue=null">
                  <option :value="null">全部</option>
                  <option v-for="f in available.filter((x) => x.role === 'DIMENSION')" :key="f.key" :value="f.key">
                    {{ f.name }}
                  </option>
                </select></label
              >
              <label v-if="editor.filter">等于<input v-model.trim="editor.equalsValue" /></label>
              <MetricConditions v-model="editor" :fields="available" :trial="library.trial && library.edit && !original?.body.pending" @revoked="resetAccess"/>
            </template>
            </fieldset>
          <MetricAssessment v-if="candidate&&((original?.body.pending&&library.review)||(!original?.body.pending&&library.edit))"
            ref="assessment" :spec="candidate" :id="original?.id" :revision="original?.revision??0" :library="library"
            :review="!!original?.body.pending" @checked="checked" @revoked="resetAccess"/>
          <fieldset v-if="library.edit && !original?.body.pending" :disabled="busy">
            <div class="actions">
              <button :disabled="!!filterProblem" @click="save('save')">保存草稿</button
              ><button class="primary" :disabled="!!filterProblem" @click="save('submit')">提交复核</button>
            </div>
          </fieldset>
          <MetricTrial v-if="original && library.trial" :key="original.id+original.revision" :item="original"
            :fields="fields(original.body.draft.dataset,original.body.draft.version)" :end="library.end" @revoked="resetAccess" />
          <fieldset v-if="original?.body.pending && library.review" :disabled="busy">
            <label v-if="inspectedSpec?.policy.rowRatio"><input type="checkbox" v-model="acceptRatio" /> 已核实逐行比值的汇总含义及适用范围</label>
            <label>复核依据<input v-model.trim="note" maxlength="300" placeholder="填写对账依据或退回原因" /></label>
            <div class="actions">
              <button @click="save('reject')">退回</button
              ><button class="primary" :disabled="!canApprove" @click="save('approve')">批准发布</button>
            </div>
          </fieldset>
          <MetricVersions v-if="original" :library="library" :item="original" :busy="busy" :formula="formula"
            @restore="save('restore',$event)" @isolated="isolated" @revoked="resetAccess"/>
        </form>
      </div>
    </template>
  </main>
</template>

<style scoped>
.metric-editor { scroll-padding-block:64px 16px; width:min(100%,770px) }
.metric-editor nav {display:flex;gap:8px;position:sticky;top:-28px;z-index:1;background:inherit;overflow-x:auto;padding:10px 0;margin-bottom:18px;border-bottom:1px solid var(--border)}
.metric-editor nav button {white-space:nowrap;border:0;background:transparent;color:var(--accent)}
@media(max-width:900px){.metric-editor nav{top:-18px}}
.editor fieldset { grid-template-columns:minmax(0,1fr) }
.editor fieldset>label { grid-template-columns:105px minmax(0,1fr) }
.editor select,.editor fieldset>* { max-width:100%;min-width:0 }
@media(max-width:520px){.editor fieldset>label {grid-template-columns: minmax(0,1fr)}}
.params {
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
  padding: 18px;
  margin: 0 0 20px;
  align-items: flex-end;
}
.params label {
  display: grid;
  gap: 6px;
  font-size: 13px;
}
.params input,
.params select {
  height: 38px;
  min-width: 110px;
}
.glossary :is(th, td):last-child {
  position: sticky;
  right: 0;
  background: #fff;
  box-shadow: -1px 0 #e5e8e3;
}
.dark .glossary :is(th, td):last-child {
  background: #202822;
}
.glossary td:last-child button {
  margin: 0;
}
.drafts {
  margin-top: 24px;
}
.sheet td p {
  font-size: 12px;
  margin-top: 4px;
  opacity: 0.7;
}
</style>
