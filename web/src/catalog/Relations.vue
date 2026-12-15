<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import KeyPairs from './KeyPairs.vue'
import { family } from './catalog'
import { api } from '../sales'
import type { Definition, Field, Arm, Directory } from '../data'
const props = defineProps<{ draft: Definition; directory: Directory; main: Field[]; canPreview: boolean }>()
const emit = defineEmits<{ apply: [string, string]; add: [Arm, Field[]]; remove: [number] }>()
type Match = {
  leftKey: string
  rightKey: string
  sampled: number
  hits: number
  duplicates: number
  sameName: boolean
}
const source = ref(''),
  view = ref(''),
  left = ref(''),
  right = ref('')
const outputs = ref<string[]>([])
const kind = ref<'LEFT' | 'INNER'>('LEFT')
const columns = ref<Field[]>([])
const sources = computed(() => props.directory.sources.filter((a) => a.id !== 'ledger' && !a.body.disabled))
const views = computed(
  () =>
    props.directory.bindings.find((b) => b.key === sources.value.find((s) => s.id === source.value)?.body.binding)
      ?.views ?? [],
)
const matches = ref<Match[]>([]),
  busy = ref(false),
  error = ref('')
const peers = computed(() => props.draft.join?.extra ?? [])
const active = ref(false)
const parent = ref(0)
const parentFields = ref<Field[]>([])
const originFields=computed(()=>parent.value===0?props.main:parentFields.value)
const more=ref<NonNullable<Arm['more']>>([])
const origins=computed(()=>[props.draft.join,...peers.value])
const compatible=computed(()=>{
  const l=originFields.value.find(f=>f.key===left.value)
  const r=columns.value.find(f=>f.key===right.value)
  return l && r && family(l.type) && family(l.type)===family(r.type)
})
let sequence=0
async function switchOrigin() {
  const request=++sequence
  parentFields.value=[]
  left.value=right.value=''
  more.value=[]
  matches.value=[]
  error.value=''
  if (!parent.value) return
  const origin=origins.value[parent.value-1]
  if (!origin?.source) return
  busy.value=true
  try {
    const fields=await api<Field[]>('data/manage',{action:'inspect',id:origin.source,view:origin.view,revision:0})
    if (request===sequence) parentFields.value=fields
  } catch { error.value='无法读取上游维表，请重新选择。' }
  finally {busy.value=false}
}
watch(()=>props.draft.join?.extra?.length,()=>{parent.value=0;void switchOrigin()})
function reset() {
  parent.value=0
  parentFields.value=[]
  more.value=[]
  matches.value = []
  error.value = ''
  left.value = ''
  right.value = ''
  columns.value = []
  outputs.value = []
}
watch(
  () => [props.draft.source, props.draft.view, props.draft.join?.source, props.draft.join?.view].join('|'),
  () => {
    reset()
    source.value = ''
    view.value = ''
  },
)
async function inspect() {
  reset()
  if (!view.value) return
  busy.value = true
  try {
    columns.value = await api<Field[]>('data/manage', {
      action: 'inspect',
      revision: 0,
      id: source.value,
      view: view.value,
    })
  } catch {
    error.value = '读取维表字段失败，请核对连接。'
  } finally {
    busy.value = false
  }
}
function changeSource() {
  view.value = views.value[0] ?? ''
  inspect()
}
async function discover(additional: boolean) {
  busy.value = true
  active.value = additional
  error.value = ''
  matches.value = []
  try {
    const join = additional ? { source: source.value, view: view.value } : props.draft.join
    matches.value = await api<Match[]>('data/manage', {
      action: 'discover',
      revision: 0,
      dataset: {
        source: props.draft.source,
        view: props.draft.view,
        join: { source: join?.source, view: join?.view },
      },
    })
    if (!matches.value.length) error.value = '样本中没有可靠候选，可手动选择匹配字段。'
  } catch {
    error.value = '无法读取权限范围内的样本。'
  } finally {
    busy.value = false
  }
}
function adopt(m: Match) {
  if (active.value) {
    more.value=[]
    left.value = m.leftKey
    right.value = m.rightKey
  } else emit('apply', m.leftKey, m.rightKey)
  matches.value = []
}
function add() {
  const aliases: Record<string, string> = {}
  const id = nextAlias()
  const fields = columns.value
    .filter((c) => outputs.value.includes(c.key))
    .map((c, i) => {
      const key = 'dim_' + id + '_' + i
      aliases[key] = c.key
      return { ...c, key, name: ('维表' + (peers.value.length + 2) + ' · ' + c.name).slice(0, 64) }
    })
  emit(
    'add',
    {
      source: source.value,
      view: view.value,
      kind: kind.value,
      parent: parent.value || undefined,
      more: more.value.slice(),
      leftKey: left.value,
      rightKey: right.value,
      outputs: aliases,
    },
    fields,
  )
  reset()
  source.value = ''
  view.value = ''
}
function nextAlias() {
  let id = 1
  while (props.draft.fields.some((f) => f.key.startsWith('dim_' + id + '_'))) id++
  return id
}
</script>
<template>
  <fieldset class="relations" :disabled="busy">
    <legend>跨源模型 · {{ 2 + peers.length }} 张表</legend>
    <div class="line">
      <b>{{ draft.view }} → {{ draft.join?.view }}</b
      ><button v-if="canPreview" @click="discover(false)">发现关联</button>
    </div>
    <div v-for="(arm, i) in peers" :key="i" class="line">
      <span
        >{{arm.parent?'维表 '+arm.parent:'主表'}}.{{ arm.leftKey }} → 维表 {{i+2}} · {{ sources.find((s) => s.id === arm.source)?.body.name }} /
        {{ arm.view }}.{{ arm.rightKey }} · {{ arm.kind === 'LEFT' ? '左关联' : '内关联' }} ·
        {{ Object.keys(arm.outputs).length }} 列</span
      >
      <button :disabled="peers.some(a=>a.parent===i+2)" :title="peers.some(a=>a.parent===i+2)?'先移除下游维表':undefined" @click="emit('remove', i)">移除维表</button>
    </div>
    <details v-if="peers.length < 3">
      <summary>添加维表</summary>
      <label
        >维表连接<select v-model="source" aria-label="维表连接" @change="changeSource">
          <option value="">请选择</option>
          <option v-for="s in sources" :key="s.id" :value="s.id">{{ s.body.name }}</option>
        </select></label
      >
      <label v-if="source"
        >维表视图<select v-model="view" @change="inspect">
          <option v-for="v in views" :key="v">{{ v }}</option>
        </select></label
      >
      <template v-if="columns.length">
        <label>上游表<select v-model="parent" aria-label="上游表" @change="switchOrigin">
          <option :value="0">主表 · {{draft.view}}</option>
          <option v-for="(edge,i) in origins" :key="i" :value="i+1">维表 {{i+1}} · {{sources.find(s=>s.id===edge?.source)?.body.name}} / {{edge?.view}}</option>
        </select></label>
        <button v-if="canPreview && !parent" @click="discover(true)">发现此表关联</button>
        <label
          >上游键<select v-model="left" @change="right='';more=[]">
            <option v-for="f in originFields" :key="f.key" :value="f.key">{{ f.name }} · {{ f.type }}</option>
          </select></label
        >
        <label
          >维表键<select v-model="right" @change="more=[]">
            <option v-for="f in columns" :key="f.key" :value="f.key">{{ f.name }} · {{ f.type }}</option>
          </select></label
        >
        <p v-if="left&&right&&!compatible" role="alert">关联字段类型不兼容</p>
        <KeyPairs v-if="compatible" v-model="more" :left="originFields" :right="columns" :first-left="left" :first-right="right" />
        <label
          >保留范围<select v-model="kind">
            <option value="LEFT">全部主表行</option>
            <option value="INNER">仅匹配行</option>
          </select></label
        >
        <div class="picks">
          <label v-for="f in columns" :key="f.key"
            ><input type="checkbox" v-model="outputs" :value="f.key" />{{ f.name }}</label
          >
        </div>
        <button :disabled="!compatible || !outputs.length" @click="add">加入模型</button>
      </template>
    </details>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="matches.length">
      <p>{{ active ? '新增维表' : '第一张维表' }} · 各取最多 1,000 行估算，提交时全量复核。重复键不能采用。</p>
      <button
        v-for="m in matches"
        :key="m.leftKey + '/' + m.rightKey"
        :disabled="!!m.duplicates || !m.hits"
        @click="adopt(m)"
      >
        {{ m.leftKey }} → {{ m.rightKey }} · 命中 {{ m.hits }} / {{ m.sampled }} · 重复 {{ m.duplicates }}
        {{ m.sameName ? '· 同名' : '' }}
      </button>
    </template>
  </fieldset>
</template>
<style scoped>
.relations {
  padding: 14px;
  display: grid;
  gap: 10px;
  background: var(--wash);
  border: 1px solid var(--border);
  border-radius: 10px;
  min-width: 0;
}
legend,
summary {
  color: var(--accent);
  font-weight: 600;
}
summary {
  cursor: pointer;
}
.line,
.picks {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
}
details label {
  margin: 8px 0;
}
.picks label {
  display: flex;
  gap: 5px;
  align-items: center;
}
.picks input {
  min-height: 0;
  width: auto;
}
</style>
