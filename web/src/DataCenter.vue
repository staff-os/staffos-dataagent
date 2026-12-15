<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import VersionGate from './catalog/VersionGate.vue'
import InputReview from './catalog/InputReview.vue'
import ModelPreflight from './catalog/ModelPreflight.vue'
import ServiceDesk from './catalog/ServiceDesk.vue'
import SourceBrowser from './catalog/SourceBrowser.vue'
import FileIntake from './catalog/FileIntake.vue'
import SourceIntake from './catalog/SourceIntake.vue'
import { formulaText } from './catalog/calculate'
import { describe as describeFilter } from './catalog/filter'
import PrepareEditor from './catalog/PrepareEditor.vue'
import {blankPlan, inputFields, modelWithPlan, stepLabel, preparationError} from './catalog/prepare'
import CredentialRotation from './catalog/CredentialRotation.vue'
import SourceMonitor from './catalog/SourceMonitor.vue'
import ConnectionHealth from './catalog/ConnectionHealth.vue'
import KeyPairs from './catalog/KeyPairs.vue'
import { family } from './catalog/catalog'
import ModelMap from './catalog/ModelMap.vue'
import Relations from './catalog/Relations.vue'
import type { Arm } from './data'
import DatasetInspector from './catalog/DatasetInspector.vue'
import { fieldChanges, hasChanges, impact } from './catalog/catalog'
import type { Library } from './metrics'
import { api, ApiError } from './sales'
import {
  roles,
  checkLabels,
  engineLabels,
  joinLabels,
  sourceTypes,
  type ConnectionCheck,
  type ConnectionDetail,
  type DirectSettings,
  type Directory,
  type Asset,
  type Source,
  type Dataset,
  type Definition,
  type Field,
  type JoinPreview,
  type ModelImpact,
  type ModelStart,
  type Policy,
  type Preview,
  type Relation,
} from './data'

const props = defineProps<{ section: string; ticket?:{id:string;owner:number;revision:number}; metrics: boolean; modelStart?: ModelStart }>()
const emit = defineEmits<{ reviewed:[]; metrics: [id: string]; createModel: [input: ModelStart] }>()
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
const title = computed(() => (sources.value ? '数据连接' : access.value ? '数据权限' : '数据模型'))
const directory = ref<Directory>()
const busy = ref(false)
const status = ref('')
const error = ref('')
const panel = ref('')
const id = ref<string>()
const revision = ref(0)
const name = ref('')
const purpose = ref('')
const grain = ref('')
const binding = ref('')
const engine = ref('MYSQL')
const defaultPort: Record<string, number> = { MYSQL: 3306, POSTGRESQL: 5432, HIVE: 10000, CLICKHOUSE: 8123 }
const connectionMode = ref<'direct' | 'registered'>('direct')
const directPassword = ref('')
const directViewNames = ref('')
const directSettings = ref<DirectSettings>()
const directViews = computed(() => directViewNames.value.split(/[,，、\s]+/).filter(Boolean))
const isDirect = computed(() => !fileEngine.value && connectionMode.value === 'direct')
const directComplete = computed(() => {
  const settings = directSettings.value
  return !!settings?.host.trim() && !!settings.database.trim() && !!settings.username.trim()
    && Number.isInteger(settings.port) && settings.port > 0 && settings.port <= 65535
    && (engine.value !== 'POSTGRESQL' || !!settings.schema.trim())
    && (!!id.value || !!directPassword.value)
})
const source = ref('')
const view = ref('')
const fields = ref<Field[]>([])
const selected = ref<string[]>([])
const preview = ref<Preview>()
const relation = ref<Relation>({ view: '', leftKey: '', rightKey: '', kind: 'LEFT' })
const relatedFields = ref<Record<string, string>>({})
const joinPreview = ref<JoinPreview>()
const keyword = ref('')
const policy = ref<Policy>()
const candidates = computed(() => directory.value?.versions ?? [])
const sourceDetail = ref<{ item: Asset<Source>; detail: ConnectionDetail }>()
const chosenView = ref('')
const sourceFields = ref<Field[]>()
const engineFilter = ref('')
const checkFilter = ref('')
const reviewing = ref<Asset<Dataset>>()
const reviewImpact = ref<ModelImpact>()
const versionToRetire = ref('')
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
const fileEngine = computed(() => ['EXCEL', 'CSV'].includes(engine.value))
const bindingOptions = computed(() => directory.value?.bindings.filter((b) => b.engine === engine.value && !b.key.startsWith('direct_')) ?? [])
const sourceResults = computed(() => directory.value?.sources.filter((s) =>
  `${s.body.name} ${s.body.binding}`.toLowerCase().includes(keyword.value.trim().toLowerCase())
  && (!engineFilter.value || connection(s.body.binding)?.engine === engineFilter.value)
  && (!checkFilter.value || checkStatus(s) === checkFilter.value)) ?? [])
const engineOptions = computed(() => [...new Set(directory.value?.bindings.map((b) => b.engine))])
const link = (key: string) => directory.value?.sources.find((s) => s.id === key)?.body
const editableSources = computed(() => directory.value?.sources.filter((s) => !s.body.disabled || s.id === source.value) ?? [])
const views = computed(() => connection(link(source.value)?.binding ?? '')?.views ?? [])
const peers = computed(() => editableSources.value.filter(s => !s.body.disabled && s.body.binding !== 'ledger' && s.body.binding !== link(source.value)?.binding))
const relatedViews = computed(() => relation.value.source
  ? connection(link(relation.value.source)?.binding ?? '')?.views ?? []
  : views.value.filter(item => item !== view.value))
function switchPeer(event: Event) {
  relation.value.source = (event.target as HTMLSelectElement).value || undefined
  relation.value.view = relation.value.source ? relatedViews.value[0] ?? '' : ''
  changeRelated()
}
function isExtra(key:string){return relation.value.extra?.some(a=>Object.hasOwn(a.outputs,key))}
const mainFields = computed(() => fields.value.filter((f) => !isExtra(f.key) && !Object.hasOwn(relatedFields.value, f.key)))
function applyKeys(left:string,right:string) {
  const a = mainFields.value.find(f=>f.key===left)
  const b = fields.value.find(f=>relatedFields.value[f.key]===right)
  const compatible = a && b && (relation.value.source ? family(a.type) && family(a.type)===family(b.type) : a.type===b.type)
  error.value = compatible ? '' : '两侧字段类型不兼容，请重新选择。'
  if (compatible) {
    if (relation.value.leftKey!==left || relation.value.rightKey!==right) relation.value.more=[]
    relation.value.leftKey=left
    relation.value.rightKey=right
  }
}
function setJoinKind(index:number, kind:Relation['kind']) {
  const edge = index === 0 ? relation.value : relation.value.extra?.[index-1]
  if (edge) edge.kind=kind
}
function addArm(arm:Arm, added:Field[]){
  relation.value.extra=[...(relation.value.extra??[]),arm]
  fields.value.push(...added)
  selected.value.push(...added.map(f=>f.key))
}
function removeArm(i:number){
  if (relation.value.extra?.some(a=>a.parent===i+2)) {
    error.value='此表仍有下游关联，请先移除依赖它的维表。'
    return
  }
  for(const edge of relation.value.extra??[]) if(edge.parent && edge.parent>i+2) edge.parent--
  const removed = relation.value.extra?.splice(i,1)[0]
  if(!removed)return
  fields.value=fields.value.filter(f=>!Object.hasOwn(removed.outputs,f.key))
  selected.value=selected.value.filter(k=>!Object.hasOwn(removed.outputs,k))
}
const rightKeys = computed(() => {
  const left = mainFields.value.find((f) => f.key === relation.value.leftKey)
  return fields.value.filter((f) => Object.hasOwn(relatedFields.value, f.key) && left && (relation.value.source ? family(f.type) && family(f.type) === family(left.type) : f.type === left.type))
})
const results = computed(
  () =>
    directory.value?.datasets.filter((d) => {
      return (
        [d.body.draft,d.body.published].some(def => def &&
          [def.name, def.view, ...def.fields.map((f) => f.name + ' ' + f.key)]
            .join(' ')
            .toLowerCase()
            .includes(keyword.value.trim().toLowerCase())) &&
        (!sourceFilter.value || [d.body.draft,d.body.published].some(x => x && (x.source===sourceFilter.value || x.join?.source===sourceFilter.value || x.join?.extra?.some(a=>a.source===sourceFilter.value)||x.preparation?.append.some(a=>a.source===sourceFilter.value)))) &&
        (!state.value || (state.value === 'open' ? !!d.body.version && !d.body.retired : d.body.submittedBy != null || hasChanges(d)))
      )
    }) ?? [],
)
const detail = computed(
  () =>
    results.value.find((d) => d.id === active.value && d.body.published && !d.body.retired) ??
    results.value.find((d) => d.body.published && !d.body.retired),
)
const editing = computed(() => directory.value?.datasets.find((d) => d.id === id.value))
const plan=ref(blankPlan())
const rawDraft = computed<Definition>(() => ({
  name: name.value.trim(),
  source: source.value,
  view: view.value,
  fields: fields.value.filter((f) => selected.value.includes(f.key)),
  grain: grain.value.trim() || undefined,
  join: relation.value.view ? { ...relation.value, extra:relation.value.extra?.map(a=>({...a,outputs:Object.fromEntries(Object.entries(a.outputs).filter(([key])=>selected.value.includes(key)))})) } : undefined,
  relatedFields: relation.value.view
    ? Object.fromEntries(Object.entries(relatedFields.value).filter(([key]) => selected.value.includes(key)))
    : undefined,
}))
const draft=computed(()=>modelWithPlan(rawDraft.value,plan.value))
const editingModel=computed(()=>!sources.value && !access.value && !preview.value && !reviewing.value)
const drawer=ref<HTMLFormElement>()
function goTo(target:'base'|'columns'|'prepare'|'review') {
  const section=drawer.value?.querySelector<HTMLElement>('.model-'+target)
  if (section instanceof HTMLDetailsElement) section.open=true
  section?.scrollIntoView({block:'start'})
  section?.focus({preventScroll:true})
}
const validDraft = computed(() => !!view.value && !!name.value.trim() && selected.value.length > 0 && draft.value.fields.length <= 64
  && !preparationError(rawDraft.value,draft.value)
  && (!relation.value.view || rightKeys.value.some((f) => relatedFields.value[f.key] === relation.value.rightKey)))
watch(draft, () => { joinPreview.value = undefined }, { deep: true })
const changes = computed(() => fieldChanges(editing.value?.body.published, draft.value))
const affected = computed(
  () => editing.value && impact(editing.value, [...(library.value?.current??[]),...(library.value?.retained??[])], directory.value?.policies ?? []),
)
const usedBy = (id: string) =>
  directory.value?.datasets
    .filter((d) => [d.body.published, d.body.draft].some((def) => def?.source === id || def?.join?.source === id || def?.join?.extra?.some(a=>a.source===id)||def?.preparation?.append.some(a=>a.source===id)))
    .map((d) => (d.body.draft ?? d.body.published)?.name)
function checkStatus(item: Asset<Source>) {
  if (item.body.disabled) return 'disabled'
  const current = directory.value?.checks[item.id]
  return current?.sourceRevision === item.revision ? current.state : 'unchecked'
}
const stateLabels: Record<string, string> = {
  READY: '正常', BINDING_UNAVAILABLE: '登记不可用', DATABASE_UNAVAILABLE: '数据库不可达', VIEW_UNAVAILABLE: '读取失败',
  INVALID_SCHEMA: '字段不符合要求', unchecked: '待检查', disabled: '已停用',
}
const dateLabel = (value: string) => new Date(value).toLocaleString('zh-CN', { hour12: false })
const reviewChanges = computed(() => reviewing.value?.body.draft
  ? fieldChanges(reviewing.value.body.published, reviewing.value.body.draft) : [])
const retireVersions = computed(() => reviewing.value ? directory.value?.retirable[reviewing.value.id] ?? [] : [])
const policyCount = computed(() => directory.value?.policies.filter((p) => p.body.enabled).length ?? 0)
const badPolicy = computed(
  () =>
    policy.value?.enabled &&
    (Object.keys(columns) as (keyof typeof columns)[]).some((k) => !policy.value![k].length),
)
function toggleField(ref: string, field: string) {
  const fields = policy.value?.modelFields
  if (!fields) return
  const selected = fields[ref] ?? []
  fields[ref] = selected.includes(field) ? selected.filter((key) => key !== field) : [...selected, field]
}
const schemaFilter = ref('')
const fieldRows = computed(() =>
  fields.value.filter((f) =>
    (f.key + ' ' + f.name).toLowerCase().includes(schemaFilter.value.trim().toLowerCase()),
  ),
)
function close() {
  panel.value = ''
  preview.value = undefined
  joinPreview.value = undefined
  sourceDetail.value = undefined
  reviewing.value = undefined
  reviewImpact.value = undefined
  directPassword.value = ''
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
        : code === 413 ? (sources.value ? '文件超过 2 MB，请缩小文件后再导入。' : '跨源输入过大，请减少选用字段，或在源端缩小视图。')
        : code === 422 ? '关联视图中的匹配键组合有重复值。请先整理为每个键一条记录，再继续。'
        : code === 400
          ? '请检查字段名称、类型、授权选项与数据视图。'
          : code === 429 ? '数据源或计算资源繁忙，请稍后重试。'
          : code === 503
            ? '连接不可用，请核对服务端配置和视图权限。'
            : e instanceof ApiError
              ? e.message
              : '请求失败，请重新加载。'
  } finally {
    busy.value = false
  }
}
function connectionDone(text:string) {
  close()
  perform(async()=>{await refresh(); status.value=text})
}
async function refresh() {
  const data = await api<Directory>('data')
  if (props.metrics && !sources.value && !access.value) library.value = await api<Library>('metrics')
  directory.value = data
}
function edit(item?: Asset<Source> | Asset<Dataset> | Asset<Policy>, start?: ModelStart) {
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
    purpose.value = body?.purpose ?? ''
    engine.value = body ? connection(body.binding)?.engine ?? 'MYSQL' : d.canDirectConnect ? 'MYSQL' : d.canImport ? 'EXCEL' : 'MYSQL'
    connectionMode.value = (body ? body.binding.startsWith('direct_') : d.canDirectConnect) ? 'direct' : 'registered'
    resetDirect()
    binding.value = body?.binding ?? bindingOptions.value[0]?.key ?? ''
    if (item && connectionMode.value === 'direct') perform(async () => {
      const saved = await api<ConnectionDetail>('data/manage', { action: 'connection', id: item.id, revision: 0 })
      if (saved.direct) {
        directSettings.value = saved.direct
        directViewNames.value = saved.direct.views.join('\n')
      }
    })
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
          modelFields: {},
        }
    if (policy.value) {
      const active = candidates.value.map((d) => d.ref)
      const kept = policy.value.datasets.filter((x) => active.includes(x))
      const modelFields = policy.value.modelFields ?? {}
      policy.value.modelFields = Object.fromEntries(Object.entries(modelFields).filter(([ref]) => active.includes(ref)))
      if (kept.length !== policy.value.datasets.length || Object.keys(modelFields).length !== Object.keys(policy.value.modelFields).length)
        status.value = '部分明细授权版本已失效，保存前请重新核对。'
      policy.value.datasets = kept
    }
  } else {
    const def = (item?.body as Dataset | undefined)?.draft
    name.value = def?.name ?? ''
    grain.value = def?.grain ?? ''
    source.value = def?.source ?? start?.source ?? d.sources.find((s) => !s.body.disabled)?.id ?? ''
    view.value = def?.view ?? start?.view ?? views.value[0] ?? ''
    fields.value = []
    selected.value = []
    inspect(def)
  }
}
function changeEngine() {
  const available = bindingOptions.value.find((b) => b.key !== 'ledger')
  binding.value = available?.key ?? ''
  resetDirect()
  status.value = error.value = ''
}
function resetDirect() {
  directSettings.value = {
    engine: engine.value, host: '', port: defaultPort[engine.value] ?? 0, database: '',
    schema: engine.value === 'POSTGRESQL' ? 'public' : '', username: '', tls: false, views: [],
  }
  directViewNames.value = directPassword.value = ''
}
function mayReplace(event:Event, former:string) {
  if (!draft.value.preparation && !relation.value.view && !editing.value?.body.published) return true
  if (window.confirm('直接切换将重置关联、字段和数据准备。保留已有配置可在已发布模型详情中使用「迁移来源」。仍要切换吗？')) return true
  ;(event.target as HTMLSelectElement).value=former
  return false
}
function changeView(event:Event) {
  if (!mayReplace(event,view.value)) return
  view.value=(event.target as HTMLSelectElement).value
  inspect()
}
function changeSource(event:Event) {
  if (!mayReplace(event,source.value)) return
  source.value=(event.target as HTMLSelectElement).value
  view.value = views.value[0] ?? ''
  inspect()
}
function inspect(saved?: Definition) {
  plan.value=saved?.preparation?JSON.parse(JSON.stringify(saved.preparation)):blankPlan()
  if(saved) saved={...saved,fields:inputFields(saved)}
  fields.value = []
  selected.value = []
  relatedFields.value = {}
  relation.value = saved?.join ? JSON.parse(JSON.stringify(saved.join)) : { view: '', leftKey: '', rightKey: '', kind: 'LEFT' }
  if (!view.value) return
  perform(async () => {
    const schema = await readFields(view.value)
    fields.value = schema.map((f) => saved?.fields.find((x) => x.key === f.key && x.type === f.type) ?? f)
    if (relation.value.view) await loadRelated(saved)
    if(saved)fields.value.push(...saved.fields.filter(f=>isExtra(f.key)))
    selected.value = (saved?.fields ?? schema).map((f) => f.key).filter((key) => fields.value.some((f) => f.key === key))
  })
}
function readFields(view: string, id = source.value) {
  return api<Field[]>('data/manage', { action: 'inspect', revision: 0, id, view })
}
async function loadRelated(saved?: Definition) {
  const schema = await readFields(relation.value.view, relation.value.source)
  const used = new Set(mainFields.value.map((f) => f.key))
  const origins = new Map(Object.entries(saved?.relatedFields ?? {}).map(([alias, key]) => [key, alias]))
  const related: Field[] = []
  const mapping: Record<string, string> = {}
  for (const field of schema) {
    const savedAlias = origins.get(field.key)
    const prefix = ('related_' + field.key.toLowerCase()).slice(0, 59)
    let alias = savedAlias ?? prefix
    for (let suffix = 2; used.has(alias); suffix++) alias = prefix + '_' + suffix
    used.add(alias)
    mapping[alias] = field.key
    const former = saved?.fields.find((f) => f.key === alias && f.type === field.type)
    related.push(former ?? { ...field, key: alias, name: ('关联 · ' + field.name).slice(0, 64) })
  }
  fields.value = [...mainFields.value, ...related]
  relatedFields.value = mapping
}
function changeRelated() {
  fields.value = mainFields.value
  selected.value = selected.value.filter((key) => !Object.hasOwn(relatedFields.value, key)&&!isExtra(key))
  relation.value.extra=[]
  relation.value.more=[]
  relatedFields.value = {}
  relation.value.leftKey = relation.value.rightKey = ''
  if (relation.value.view) perform(loadRelated)
}
function previewJoin() {
  perform(async () => {
    joinPreview.value = await api<JoinPreview>('data/manage', { action: 'previewJoin', revision: 0, dataset: draft.value })
  })
}
function save(action: string) {
  perform(async () => {
    const base = { action, id: id.value, revision: revision.value }
    if (sources.value && isDirect.value && directSettings.value) {
      const settings = directSettings.value
      const input = { ...base, action: action === 'test' ? 'testDirect' : 'saveDirect',
        source: { name: name.value.trim(), purpose: purpose.value.trim() || undefined },
        direct: {
          settings: { ...settings, host: settings.host.trim(), database: settings.database.trim(),
            schema: settings.schema.trim(), username: settings.username.trim(), views: directViews.value },
          password: directPassword.value || undefined,
        },
      }
      const result = await api<ConnectionCheck>('data/manage', input)
      if (action === 'test') {
        status.value = checkLabels[result.state]
        return
      }
    } else if (sources.value) {
      const result = await api<ConnectionCheck>('data/manage', {
        ...base,
        source: {
          binding: binding.value, name: name.value.trim() || (action === 'test' ? '连接检查' : ''),
          purpose: purpose.value.trim() || undefined,
        },
      })
      if (action === 'test') {
        await refresh()
        status.value = checkLabels[result.state]
        return
      }
    } else if (access.value) {
      const body = policy.value!
      const modelFields = Object.fromEntries(Object.entries(body.modelFields).filter(([, keys]) => keys.length))
      await api('data/access', { revision: revision.value, policy: { ...body, modelFields },requestId:props.ticket?.id,requestRevision:props.ticket?.revision })
      if(props.ticket){emit('reviewed');return}
    } else {
      const dataset = draft.value
      await api('data/manage', { ...base, dataset })
    }
    close()
    await refresh()
    status.value = action === 'submit' ? '已提交复核。' : '已保存'
  })
}
function openConnection(item: Asset<Source>) {
  close()
  perform(async () => {
    const detail = await api<ConnectionDetail>('data/manage', { action: 'connection', id: item.id, revision: 0 })
    sourceDetail.value = { item, detail }
    chosenView.value = ''
    sourceFields.value = undefined
    panel.value = item.body.name + ' · 连接详情'
  })
}
function monitorAction(action: string, minutes?: number) {
  const source = sourceDetail.value
  if (!source) return
  const { item, detail } = source
  perform(async () => {
    if (action==='activity') {
      const current = await api<ConnectionDetail>('data/manage', { action:'connection', id:item.id, revision:0 })
      if (sourceDetail.value===source) source.detail.monitor.pool = current.monitor.pool
      return
    }
    await api('data/manage', { action, id:item.id, revision:item.revision, version:detail.monitor.watch.revision, minutes })
    const fresh = await api<ConnectionDetail>('data/manage', { action:'connection', id:item.id, revision:0 })
    const next = await api<Directory>('data')
    if (sourceDetail.value === source) {
      source.detail = fresh
      directory.value = next
      status.value = action === 'watch' ? '巡检计划已保存' : action === 'diagnose' ? '已完成检查' : '已更新比较基准'
    }
  })
}
function inspectSource() {
  const item = sourceDetail.value?.item
  sourceFields.value = undefined
  if (!item || !chosenView.value) return
  perform(async () => {
    sourceFields.value = await api<Field[]>('data/manage', { action: 'inspect', id: item.id, view: chosenView.value, revision: 0 })
  })
}
const matchingModel = computed(() => directory.value?.datasets.find((asset) =>
  !asset.body.retired && asset.body.published?.source === sourceDetail.value?.item.id
  && asset.body.published?.view === chosenView.value))
function switchConnection(item: Asset<Source>) {
  if (!item.body.disabled && !window.confirm('停用后，该连接的模型、指标和作品将暂停取数。确定停用？')) return
  perform(async () => {
    await api('data/manage', { id: item.id, revision: item.revision, action: item.body.disabled ? 'enableSource' : 'disableSource' })
    close()
    await refresh()
    status.value = item.body.disabled ? '连接已恢复。' : '连接已停用。'
  })
}
function openReview(item: Asset<Dataset>) {
  close()
  reviewing.value = item
  versionToRetire.value = ''
  panel.value = '检查与发布 · ' + (item.body.draft ?? item.body.published)?.name
  loadImpact()
}
function loadImpact() {
  const item = reviewing.value
  reviewImpact.value = undefined
  if (!item?.body.version) return
  perform(async () => {
    reviewImpact.value = await api<ModelImpact>('data/publish', {
      action: 'impact', id: item.id, revision: item.revision,
      version: versionToRetire.value ? Number(versionToRetire.value.split('@').at(-1)) : undefined,
    })
  })
}
function review(action: string) {
  const item = reviewing.value
  if (!item) return
  if (action==='approve' && item.body.rollback && !window.confirm('将 v'+item.body.rollback.target+' 的定义发布为 v'+(item.body.version+1)+'，'+(item.body.rollback.isolate?'同时停用原版并中断其全部引用':'保留原版和现有引用')+'。确认批准？')) return
  if (action === 'retire' && !window.confirm('停用后，引用这个版本的指标与作品将无法取数。确定停用？')) return
  perform(async () => {
    await api('data/publish', {
      action, id: item.id, revision: item.revision,
      version: action === 'retire' ? Number(versionToRetire.value.split('@').at(-1)) : undefined,
    })
    close()
    await refresh()
    status.value = action === 'approve' ? '已发布新版本。请核对新版本授权。' : action === 'reject' ? '已退回草稿。' : '版本已停用。'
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
function restoreVersion(item: Asset<Dataset>, version: number) {
  if (!window.confirm('将 v' + version + ' 恢复为待编辑草稿？已发布版本保持不变。')) return
  perform(async () => {
    await api('data/manage', { action:'restoreVersion', id:item.id, revision:item.revision, version })
    await refresh()
    status.value = '已恢复为草稿。请在编辑中核对，再提交复核。'
  })
}
function show(item: Asset<Dataset>, version = item.body.version) {
  close()
  perform(async () => {
    preview.value = await api<Preview>('data/preview', { id: item.id, version })
    const label = directory.value?.modelDefinitions[item.id+'@'+version]?.name ?? item.body.published!.name
    panel.value = label + ' · 已发布 v' + version
  })
}
perform(refresh).then(() => {
  if(props.ticket && directory.value?.canAuthorize){
    edit(directory.value.policies.find(p=>p.body.subject==='USER' && p.body.member===props.ticket?.owner))
    if(policy.value)policy.value.member=props.ticket.owner
    panel.value='审批数据申请 · 核对现有权限及本次变更'
  }
  if (props.modelStart && directory.value?.canManage) edit(undefined, props.modelStart)
})
</script>

<template>
  <main class="center wrap" :aria-busy="busy">
    <div class="head">
      <div>
        <h1>{{ title }}</h1>
        <p>
          {{
            sources
              ? '直接配置只读数据库连接，或上传 Excel、CSV 文件。'
              : access
                ? '按 StaffOS 用户或主组织分配数据，个人策略优先。'
                : '维护业务字段和已发布版本。预览最多显示 20 条授权记录。'
          }}
        </p>
      </div>
      <div class="controls">
        <input v-if="!access" v-model="keyword" :placeholder="'搜索' + title" type="search" />
        <button :disabled="busy" @click="perform(refresh)">刷新</button>
        <SourceIntake v-if="sources&&directory?.canManage" :directory="directory" :disabled="busy" @revoked="revoked" @done="connectionDone" />
        <button v-if="allowed" class="primary" :disabled="busy" @click="edit()">新增{{ title }}</button>
      </div>
    </div>
    <p v-if="!panel && error" role="alert">{{ error }}</p>
    <p v-if="!panel && status" role="status">{{ status }}</p>
    <p v-if="!directory && busy">正在加载…</p>
    <div v-if="directory" class="data-toolbar">
      <template v-if="sources">
        <b>{{ sourceResults.length }} 个连接</b>
        <select aria-label="按数据库筛选" v-model="engineFilter">
          <option value="">全部数据库</option>
          <option v-for="entry in engineOptions" :key="entry" :value="entry">{{ engineLabels[entry] }}</option>
        </select>
        <select aria-label="按检查状态筛选" v-model="checkFilter">
          <option value="">全部状态</option>
          <option v-for="(label, code) in stateLabels" :key="code" :value="code">{{ label }}</option>
        </select>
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
        <select v-if="directory.sources.length" aria-label="按数据连接筛选" v-model="sourceFilter">
          <option value="">全部连接</option>
          <option v-for="s in directory.sources" :key="s.id" :value="s.id">{{ s.body.name }}</option>
        </select>
        <span>{{ results.length }} 个数据模型</span>
      </template>
    </div>
    <ServiceDesk v-if="!sources && !access && directory?.canSchedule" :directory="directory" @revoked="revoked" />
    <ConnectionHealth v-if="sources && directory?.canManage" :items="sourceResults" :checks="directory.checks" :busy="busy"
      @running="value=>{ busy=value; if(!value) perform(refresh) }" @checked="(key,result) => { if (directory) directory.checks[key] = result }"
      @revoked="revoked" @inspect="openConnection" />
    <SourceBrowser v-if="sources && directory?.canManage" :directory="directory" :items="sourceResults" :busy="busy"
      @open="openConnection" @create="emit('createModel',$event)" @revoked="revoked" />
    <section v-if="directory" class="sheet table" :inert="sources && busy">
      <table v-if="sources">
        <thead>
          <tr>
            <th>名称</th>
            <th>连接类型</th>
            <th>连接引用</th>
            <th>检查状态</th>
            <th>下游模型</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="s in sourceResults" :key="s.id">
            <td><button @click="openConnection(s)">{{ s.body.name }}</button></td>
            <td>{{ engineLabels[connection(s.body.binding)?.engine ?? ''] ?? '不可用' }}</td>
            <td>{{ s.body.binding }}</td>
            <td>{{ stateLabels[checkStatus(s)] }}<br/>
              <button v-if="directory.alerts?.[s.id]" style="color:#a44312" @click="openConnection(s)">{{ directory.alerts[s.id] }}</button>
              <small v-if="directory.checks[s.id]?.sourceRevision === s.revision">{{dateLabel(directory.checks[s.id].at)}}</small>
            </td>
            <td>{{ usedBy(s.id)?.join('、') || '暂无引用' }}</td>
            <td>
              <button @click="edit(s)">{{ s.id === 'ledger' ? '检查' : '编辑' }}</button
              ><button v-if="s.id !== 'ledger'" @click="switchConnection(s)">{{ s.body.disabled ? '恢复' : '停用' }}</button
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
            <th>数据模型</th>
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
              {{ d.body.version ? (d.body.retired ? '已停用 v' : '已发布 v') + d.body.version : '草稿'
              }}<span v-if="d.body.rollback"> · 待回滚至 v{{d.body.rollback.target}} 定义</span><span v-else-if="d.body.submittedBy != null"> · 待复核</span><span v-else-if="d.body.version && hasChanges(d)"> · 有修改</span>
            </td>
            <td>
              <button v-if="d.body.version && !d.body.retired && directory.canPreview" @click="show(d)">预览</button>
              <button v-if="d.id !== 'sales' && directory.canManage" :disabled="!!d.body.rollback" @click="edit(d)">编辑</button>
              <button v-if="d.id !== 'sales' && directory.canPublish && (d.body.submittedBy != null || d.body.version)" @click="openReview(d)">检查与发布</button>
              <button v-if="!d.body.version && directory.canManage" @click="remove(d)">删除</button>
            </td>
          </tr>
        </tbody>
      </table>
      <p v-if="access && !directory.policies.length" class="empty">暂无扩展授权。初始化账户由部署配置维护。</p>
      <p v-if="sources && !sourceResults.length" class="empty">暂无匹配的连接</p>
      <p v-if="!sources && !access && !results.length" class="empty">暂无匹配的数据模型</p>
    </section>
    <DatasetInspector
      v-if="directory && !sources && !access && detail && !busy"
      :key="detail.id + detail.revision"
      :directory="directory"
      :library="library"
      :item="detail"
      @preview="show(detail,$event)"
      @restore="restoreVersion(detail,$event)" @done="connectionDone"
      @metrics="emit('metrics', $event)"
      @revoked="revoked"
    />
    <div v-if="panel && directory" class="shade" @click.self="!busy && close()" @keydown.esc="!busy && close()">
      <form ref="drawer" class="editor" :class="{'model-editor':editingModel}" role="dialog" aria-modal="true" :aria-label="panel" @submit.prevent>
        <div class="line">
          <h2>{{ panel }}</h2>
          <button type="button" :disabled="busy" @click="close()">关闭</button>
        </div>
        <nav v-if="editingModel" aria-label="模型编辑步骤" class="model-nav">
          <button type="button" @click="goTo('base')">来源与关联</button>
          <button type="button" @click="goTo('columns')">业务字段 · {{selected.length}}</button>
          <button v-if="source && source!=='ledger' && view" type="button" @click="goTo('prepare')">数据准备</button>
          <button type="button" @click="goTo('review')">核对与提交</button>
        </nav>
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
        <fieldset v-else-if="sourceDetail" :disabled="busy">
          <p>{{ engineLabels[connection(sourceDetail.item.body.binding)?.engine ?? ''] ?? '不可用' }} · {{ stateLabels[checkStatus(sourceDetail.item)] }}</p>
          <p v-if="sourceDetail.detail.file">{{ sourceDetail.detail.file.rows }} 行<span v-if="sourceDetail.detail.file.sheet"> · {{ sourceDetail.detail.file.sheet }}</span></p>
          <p v-if="sourceDetail.detail.direct">
            {{ sourceDetail.detail.direct.host }}:{{ sourceDetail.detail.direct.port }}/{{ sourceDetail.detail.direct.database }}
            <span v-if="sourceDetail.detail.direct.tls"> · TLS</span>
          </p>
          <CredentialRotation v-if="sourceDetail.detail.direct && directory.canDirectConnect" :item="sourceDetail.item" :detail="sourceDetail.detail" @done="connectionDone" @revoked="revoked" />
          <SourceMonitor v-if="!sourceDetail.item.body.disabled" :key="sourceDetail.detail.monitor.watch.revision" :monitor="sourceDetail.detail.monitor" @change="monitorAction" />
          <p v-if="sourceDetail.item.body.purpose">{{ sourceDetail.item.body.purpose }}</p>
          <label>授权视图
            <select v-model="chosenView" @change="inspectSource" :disabled="sourceDetail.item.body.disabled">
              <option value="">选择视图</option>
              <option v-for="entry in connection(sourceDetail.item.body.binding)?.views" :key="entry">{{ entry }}</option>
            </select>
          </label>
          <div v-if="sourceFields" class="table">
            <table>
              <thead><tr><th>物理字段</th><th>业务名称</th><th>类型</th></tr></thead>
              <tbody>
                <tr v-for="f in sourceFields" :key="f.key"><td>{{ f.key }}</td><td>{{ f.name }}</td><td>{{ f.type }}</td></tr>
              </tbody>
            </table>
            <div class="actions">
              <button v-if="matchingModel && directory.canPreview" @click="show(matchingModel)">预览已发布模型</button>
              <button class="primary" v-if="directory.canManage" @click="emit('createModel', { source: sourceDetail.item.id, view: chosenView })">从此视图建模</button>
            </div>
          </div>
          <div class="review">
            <b>相关模型</b><p>{{ usedBy(sourceDetail.item.id)?.join('、') || '暂无引用' }}</p>
            <b>检查记录</b>
            <ul v-if="sourceDetail.detail.checks.length">
              <li v-for="check in sourceDetail.detail.checks" :key="check.revision">
                {{ dateLabel(check.body.at) }} · {{ check.actor ? '用户 ' + check.actor : '系统巡检' }} · 连接修订 {{ check.body.sourceRevision }} · {{ checkLabels[check.body.state] }}
                <details v-if="check.body.views?.length">
                  <summary>查看 {{check.body.views.length}} 个视图的检查结果</summary>
                  <p v-for="v in check.body.views" :key="v.view">{{v.view}} · {{v.state === 'READY' ? v.fieldCount + ' 个字段' : checkLabels[v.state]}} · {{v.millis}} ms</p>
                </details>
              </li>
            </ul>
            <p v-else>暂无检查记录</p>
            <b>配置变更</b>
            <ul v-if="sourceDetail.detail.changes.length">
              <li v-for="change in sourceDetail.detail.changes" :key="change.revision">
                {{ dateLabel(change.at) }} · 用户 {{ change.actor }} · v{{ change.revision }} ·
                {{ change.revision === 1 ? '创建' : '更新' }} · {{ change.body.disabled ? '停用' : '启用' }}
              </li>
            </ul>
            <p v-else>暂无配置变更</p>
          </div>
        </fieldset>
        <fieldset v-else-if="reviewing" :disabled="busy">
          <p v-if="reviewImpact">
            v{{ versionToRetire ? versionToRetire.split('@').at(-1) : reviewing.body.version }} 的已记录依赖 ·
            {{ reviewImpact.metrics }} 个指标 · {{ reviewImpact.studies }} 份分析 · {{ reviewImpact.boards }} 张看板 ·
            {{ reviewImpact.subscriptions }} 个报告订阅 · {{ reviewImpact.policies }} 条授权
          </p>
          <template v-if="reviewing.body.submittedBy != null && reviewing.body.draft">
            <p>提交人 {{ reviewing.body.submittedBy }} · {{ reviewing.body.draft.view }} · {{ reviewing.body.draft.grain }}</p>
            <InputReview :id="reviewing.id" :revision="reviewing.revision" :key="reviewing.id+reviewing.revision" @revoked="revoked" />
            <section v-if="reviewing.body.draft.preparation">
              <b>数据准备</b>
              <p v-for="a in reviewing.body.draft.preparation.append" :key="a.source+a.view">追加 {{link(a.source)?.name}} / {{a.view}} · {{Object.entries(a.mapping).map(([key,v])=>v+' → '+key).join('、')}}</p>
              <p v-for="(s,i) in reviewing.body.draft.preparation.steps" :key="i">{{i+1}}. {{stepLabel(s)}}</p>
              <p v-for="calc in reviewing.body.draft.preparation.calculations" :key="calc.key">逐行计算 · {{calc.name}} = {{formulaText(calc,reviewing.body.draft.fields)}}</p>
              <p v-if="reviewing.body.draft.preparation.filter">固定筛选 · {{describeFilter(reviewing.body.draft.preparation.filter, reviewing.body.draft.fields)}}</p>
              <p v-if="reviewing.body.draft.preparation.keys.length">按 {{reviewing.body.draft.preparation.keys.join('、')}} 去重 · 优先 {{reviewing.body.draft.preparation.orderBy || '固定排序'}}</p>
            </section>
            <p v-for="(a,i) in reviewing.body.draft.join?.extra" :key="i">{{a.parent?'维表 '+a.parent:'主表'}} → 维表 {{i+2}} · {{link(a.source)?.name}} / {{a.view}} · {{a.leftKey}} = {{a.rightKey}} <span v-for="p in a.more" :key="p.leftKey">且 {{p.leftKey}} = {{p.rightKey}} </span>· {{joinLabels[a.kind]}}</p>
            <p v-if="reviewing.body.draft.join">
              {{ joinLabels[reviewing.body.draft.join.kind] }} ·
              {{ reviewing.body.draft.view }}.{{ reviewing.body.draft.join.leftKey }} =
              {{ link(reviewing.body.draft.join.source || reviewing.body.draft.source)?.name }} / {{ reviewing.body.draft.join.view }}.{{ reviewing.body.draft.join.rightKey }}
              <span v-for="pair in reviewing.body.draft.join.more" :key="pair.leftKey"> 且 {{pair.leftKey}} = {{pair.rightKey}}</span>
            </p>
            <div class="review">
              <b>发布差异</b>
              <ul v-if="reviewChanges.length"><li v-for="change in reviewChanges" :key="change">{{ change }}</li></ul>
              <p v-else>字段与上一版一致</p>
              <ul><li v-for="f in reviewing.body.draft.fields" :key="f.key">{{ f.name }} · {{ f.key }} · {{ roles[f.role] }}</li></ul>
              <p v-if="!reviewing.body.rollback">旧版本继续按原授权执行。请核对受影响作品后再迁移。</p>
            </div>
            <div v-if="reviewing.body.rollback" class="review">
              <b>回滚复核 · 恢复 v{{reviewing.body.rollback.target}} 为 v{{reviewing.body.version+1}}</b>
              <p>原因 · {{reviewing.body.rollback.reason}}</p>
              <p v-if="reviewing.body.rollback.isolate" role="alert">同时停用 v{{reviewing.body.version}}，仍引用它的内容会停止取数。</p>
              <p v-else>原版继续服务，已有引用不变。新版本须单独授权。</p>
            </div>
            <VersionGate v-if="reviewing.body.version" :item="reviewing" :directory="directory" review @revoked="revoked" />
            <ModelPreflight v-if="directory.canProfile" :id="reviewing.id" :revision="reviewing.revision" @revoked="revoked"/>
            <div class="actions">
              <button @click="review('reject')">退回草稿</button>
              <button class="primary" @click="review('approve')">批准发布</button>
            </div>
          </template>
          <template v-if="retireVersions.length && !reviewing.body.rollback">
            <label>要停用的版本
              <select v-model="versionToRetire" @change="loadImpact">
                <option value="">选择版本</option>
                <option v-for="version in retireVersions" :key="version.ref" :value="version.ref">{{ version.name }} · v{{ version.ref.split('@').at(-1) }}</option>
              </select>
            </label>
            <button :disabled="!versionToRetire || !reviewImpact" @click="review('retire')">停用所选版本</button>
          </template>
        </fieldset>
        <fieldset v-else :disabled="busy">
          <label v-if="!access" class="model-base" tabindex="-1">名称<input v-model="name" maxlength="64" :disabled="id === 'ledger'" /></label>
          <template v-if="sources">
            <label v-if="!id">来源类型
              <select v-model="engine" aria-label="来源类型" @change="changeEngine">
                <optgroup v-for="group in sourceTypes" :key="group.label" :label="group.label">
                  <option v-for="entry in group.engines" :key="entry" :value="entry">{{ engineLabels[entry] }}</option>
                </optgroup>
              </select>
            </label>
            <template v-if="!id && fileEngine">
              <FileIntake v-if="directory.canImport" :key="engine" :engine="engine" :name="name"
                :scope="directory.importScope" @pending="busy = $event" @done="connectionDone" @revoked="revoked" />
              <p v-else>当前账号或部署未启用文件导入。</p>
            </template>
            <template v-else>
              <label v-if="!id && directory.canDirectConnect">连接配置
                <select v-model="connectionMode" aria-label="连接配置" @change="status = ''">
                  <option value="direct">直接填写</option>
                  <option value="registered">选择已登记连接</option>
                </select>
              </label>
              <template v-if="isDirect && directSettings">
                <label>数据库地址<input v-model="directSettings.host" maxlength="253" placeholder="主机名或 IPv4 地址" /></label>
                <label>端口<input type="number" v-model.number="directSettings.port" min="1" max="65535" /></label>
                <label>数据库<input v-model="directSettings.database" maxlength="63" /></label>
                <label v-if="engine === 'POSTGRESQL'">Schema<input v-model="directSettings.schema" maxlength="63" /></label>
                <label>用户名<input v-model="directSettings.username" maxlength="64" autocomplete="off" /></label>
                <label>密码
                  <input type="password" v-model="directPassword" maxlength="512" autocomplete="new-password"
                    :placeholder="id ? '留空继续使用已保存密码' : undefined" />
                </label>
                <label><input type="checkbox" v-model="directSettings.tls" />启用 TLS</label>
                <label>授权视图
                  <textarea v-model="directViewNames" rows="3" placeholder="例如 orders_v、products_v，使用逗号或换行分隔" />
                </label>
                <p>使用可读取这些视图的只读账号，可以先测试连通性再填写视图。</p>
              </template>
              <template v-else>
                <label v-if="!fileEngine">服务器连接<select v-model="binding" :disabled="id === 'ledger'" @change="status = ''">
                  <option value="" disabled>选择已登记连接</option>
                  <option v-for="b in bindingOptions.filter((entry) => id || entry.key !== 'ledger')" :key="b.key" :value="b.key">
                    {{ engineLabels[b.engine] }} · {{ b.key }}
                  </option>
                </select></label>
                <p v-if="binding">授权视图 · {{ connection(binding)?.views.join('、') }}</p>
                <p v-else>该类型需要部署方先登记只读连接。</p>
              </template>
              <label v-if="id !== 'ledger'">用途<input v-model="purpose" maxlength="64" /></label>
              <div class="actions">
                <button :disabled="isDirect ? !directComplete : !binding" @click="save('test')">测试连接</button>
                <button v-if="id !== 'ledger'"
                  :disabled="!name.trim() || (isDirect ? !directComplete || !directViews.length : !binding)"
                  class="primary" @click="save('source')">保存数据连接</button>
              </div>
            </template>
          </template>
          <template v-else-if="access && policy">
            <label
              >授权对象<select v-model="policy.subject" :disabled="!!id||!!ticket">
                <option value="USER">用户</option>
                <option value="ORG">主组织</option>
              </select></label
            >
            <label
              >StaffOS 编号<input type="number" v-model.number="policy.member" min="1" :disabled="!!id||!!ticket"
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
                <strong>现有明细授权</strong>
                <label v-for="entry in candidates.filter((v) => v.legacy)" :key="entry.ref"
                  ><input v-model="policy.datasets" type="checkbox" :value="entry.ref" />{{ entry.name }} v{{ entry.ref.split('@').at(-1) }}</label
                >
                <p>现有明细授权需要全部销售指标、区域和渠道分组权限。</p>
              </div>
              <div v-for="entry in candidates.filter((v) => !v.legacy)" :key="entry.ref" class="checks">
                <strong>{{ entry.name }} v{{ entry.ref.split('@').at(-1) }}</strong>
                <label v-for="f in entry.fields" :key="f.key">
                  <input :checked="policy.modelFields[entry.ref]?.includes(f.key)" type="checkbox"
                    @change="toggleField(entry.ref, f.key)" />{{ f.name }}
                </label>
              </div>
            </template>
            <div class="actions">
              <p v-if="badPolicy" role="alert">每个授权范围至少选择一项。</p>
              <button :disabled="!!badPolicy" class="primary" @click="save('policy')">{{ticket?'批准并保存授权':'保存授权'}}</button>
            </div>
          </template>
          <template v-else>
            <label
              >数据连接<select
                :value="source"
                aria-label="数据连接"
                @change="changeSource"
              >
                <option v-for="s in editableSources" :key="s.id" :value="s.id" :disabled="s.body.disabled">{{ s.body.name }}</option>
              </select></label
            >
            <label>每行代表什么<input v-model="grain" maxlength="64" placeholder="例如一笔入账事件" /></label>
            <label
              >主视图<select :value="view" aria-label="主视图" @change="changeView">
                <option v-for="v in views" :key="v">{{ v }}</option>
              </select></label
            >
            <template v-if="source !== 'ledger' && (peers.length || relatedViews.length || relation.view)">
              <label>关联数据源
                <select aria-label="关联数据源" :value="relation.source ?? ''" @change="switchPeer">
                  <option value="">当前连接</option>
                  <option v-for="s in peers" :key="s.id" :value="s.id">{{ s.body.name }} · {{ connection(s.body.binding)?.engine }}</option>
                </select>
              </label>
              <p v-if="relation.source" class="join-note">跨源多对一 · 最多 4 张维表，单表最多 100 万行，按权限分批落盘。请预览匹配率，两个来源的更新时间可能不同。</p>
              <label>关联视图
                <select v-model="relation.view" aria-label="关联视图" @change="changeRelated">
                  <option value="">无（单表）</option>
                  <option v-for="item in relatedViews" :key="item">{{ item }}</option>
                </select>
              </label>
              <template v-if="relation.view">
                <label>关联方式
                  <select v-model="relation.kind" aria-label="关联方式">
                    <option value="LEFT">左关联 · 保留主视图全部记录</option>
                    <option value="INNER">内关联 · 仅保留匹配记录</option>
                  </select>
                </label>
                <label>主视图关联字段
                  <select v-model="relation.leftKey" aria-label="主视图关联字段" @change="relation.rightKey = '';relation.more=[]">
                    <option value="">选择字段</option>
                    <option v-for="field in mainFields" :key="field.key" :value="field.key">{{ field.key }} · {{ field.type }}</option>
                  </select>
                </label>
                <label>关联视图匹配字段
                  <select v-model="relation.rightKey" aria-label="关联视图匹配字段" @change="relation.more=[]" :disabled="!relation.leftKey">
                    <option value="">选择相同类型的字段</option>
                    <option v-for="field in rightKeys" :key="field.key" :value="relatedFields[field.key]">
                      {{ relatedFields[field.key] }} · {{ field.type }}
                    </option>
                  </select>
                </label>
              </template>
            </template>
            <KeyPairs v-if="relation.view" v-model="relation.more" :first-left="relation.leftKey" :first-right="relation.rightKey"
              :left="mainFields" :same="!relation.source" :right="fields.filter(f=>Object.hasOwn(relatedFields,f.key)).map(f=>({...f,key:relatedFields[f.key]}))" />
            <ModelMap v-if="relation.view" :model="draft" :directory="directory"
              :editor="{main:mainFields,related:fields.filter(f=>Object.hasOwn(relatedFields,f.key)),mapping:relatedFields}"
              @pair="applyKeys" @mode="setJoinKind"/>
            <Relations v-if="relation.source && relation.view" :directory="directory" :draft="draft" :can-preview="directory.canPreview" :main="mainFields" @apply="applyKeys" @add="addArm" @remove="removeArm"/>
            <div class="checks model-columns" tabindex="-1">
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
                    <th>说明</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="f in fieldRows" :key="f.key">
                    <td>
                      <label>
                        <input type="checkbox" v-model="selected" :value="f.key" />
                        {{ relatedFields[f.key] ? relation.view + '.' + relatedFields[f.key] : f.key }}
                      </label>
                      <p>{{ f.type }}</p>
                    </td>
                    <td><input :aria-label="f.key + ' 的名称'" v-model="f.name" maxlength="64" /></td>
                    <td>
                      <select :aria-label="f.key + ' 的角色'" v-model="f.role">
                        <option v-for="(v, k) in roles" :key="k" :value="k">{{ v }}</option>
                      </select>
                    </td>
                    <td><input :aria-label="f.key + ' 的说明'" v-model="f.description" maxlength="240" /></td>
                  </tr>
                </tbody>
              </table>
            </div>
            <PrepareEditor class="model-prepare" tabindex="-1" v-if="source && source!=='ledger' && view" v-model="plan" :raw="rawDraft" :draft="draft" :directory="directory" :valid="validDraft" @revoked="revoked" />
            <div class="review model-review" tabindex="-1">
              <b>发布前核对 · {{ changes.length }} 项变化</b>
              <p v-if="preparationError(rawDraft,draft)" role="alert">{{preparationError(rawDraft,draft)}}</p>
              <ul>
                <li v-for="(change, i) in changes" :key="i">{{ change }}</li>
              </ul>
              <p v-if="editing?.body.version">
                旧版本保留原授权。当前可见的关联指标：{{
                  library ? affected?.metrics.map((m) => m.spec.name).join('、') || '无' : '未获查看权限'
                }}。扩展授权：{{ directory.canAuthorize ? affected?.policies.length : '未获查看权限' }}。
              </p>
            </div>
            <div class="actions">
              <button v-if="relation.view && directory.canPreview" :disabled="!validDraft" @click="previewJoin">预览关联结果</button>
              <button :disabled="!validDraft" @click="save('save')">保存草稿</button>
              <button class="primary" :disabled="!validDraft || !grain.trim()" @click="save('submit')">提交复核</button>
            </div>
            <section v-if="joinPreview" aria-label="关联预览">
              <p v-if="draft.preparation">这是数据准备前的关联结果，请用「预览处理结果」核对最终输出。</p>
              <p>主视图 {{ joinPreview.summary.mainRows }} 行 · 关联结果 {{ joinPreview.summary.resultRows }} 行 ·
                未匹配 {{ joinPreview.summary.unmatchedRows }} 行（其中空关联键 {{ joinPreview.summary.emptyKeys }} 行）</p>
                <p v-if="joinPreview.summary.mainRows">匹配率 {{ ((1 - joinPreview.summary.unmatchedRows / joinPreview.summary.mainRows) * 100).toFixed(1) }}% · {{ relation.kind === 'LEFT' ? '未匹配的关联列显示为空' : '未匹配记录将从结果中移除' }}</p>
              <div class="table">
                <table v-if="joinPreview.preview.rows.length">
                  <thead><tr><th v-for="field in joinPreview.preview.fields" :key="field.key">{{ field.name }}</th></tr></thead>
                  <tbody>
                    <tr v-for="(row, index) in joinPreview.preview.rows" :key="index">
                      <td v-for="field in joinPreview.preview.fields" :key="field.key">{{ row[field.key] ?? '—' }}</td>
                    </tr>
                  </tbody>
                </table>
                <p v-else>没有符合权限和关联条件的记录</p>
              </div>
            </section>
          </template>
        </fieldset>
      </form>
    </div>
  </main>
</template>
