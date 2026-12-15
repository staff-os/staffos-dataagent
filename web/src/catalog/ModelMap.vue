<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { Definition, Directory, Field } from '../data'
import { predicateKeys } from './metricFilters'
import { formulaText, references } from './calculate'
import { key, type Library, type Release } from '../metrics'

const props = defineProps<{
  model: Definition
  directory: Directory
  editor?: { main: Field[]; related: Field[]; mapping: Record<string,string> }
  library?: Library
  id?: string
  version?: number
}>()
const emit = defineEmits<{ pair:[left:string,right:string]; mode:[index:number,kind:'LEFT'|'INNER'] }>()
const join = computed(() => props.model.join)
const edges = computed(() => join.value ? [join.value, ...(join.value.extra ?? [])] : [])
const sourceName = (id?:string) => props.directory.sources.find(s=>s.id===(id || props.model.source))?.body.name
const selected = ref('')
const left = ref('')
const dragging = ref('')
watch(() => [props.model.source,props.model.view,join.value?.view,join.value?.source,join.value?.leftKey], () => {
  left.value = join.value?.leftKey ?? ''
  dragging.value = ''
}, { immediate:true })

function locate(field:Field) {
  for (const a of join.value?.extra ?? []) {
    if (Object.hasOwn(a.outputs,field.key)) return { source:a.source, view:a.view, column:a.outputs[field.key] }
  }
  const alias = props.model.relatedFields?.[field.key]
  if (join.value && alias) return { source:join.value.source,view:join.value.view,column:alias }
  return { source:props.model.source,view:props.model.view,column:field.key }
}
const field = computed(() => props.model.fields.find(f => f.key===selected.value) ?? props.model.fields[0])
const formulas = computed(()=>props.model.preparation?.calculations??[])
// 按声明顺序逆向找原始字段，正向找会被它影响的计算列。
const lineage = computed(() => {
  const wanted = new Set(field.value ? [field.value.key] : [])
  const rules = [...formulas.value].reverse().filter(c=>{
    if (!wanted.has(c.key)) return false
    wanted.delete(c.key)
    references(c).forEach(k=>wanted.add(k))
    return true
  }).reverse()
  const sources = props.model.fields.filter(f=>wanted.has(f.key)).flatMap(f=>[
    {...locate(f),field:f,append:false},
    ...(props.model.preparation?.append??[]).map(a=>({
      source:a.source, view:a.view, column:a.mapping[f.key]??f.key, field:f, append:true,
    })),
  ])
  const affected = new Map<string,string[]>()
  if (field.value) affected.set(field.value.key,[])
  for (const c of formulas.value) {
    const input=references(c).find(k=>affected.has(k))
    if (input) affected.set(c.key,[...affected.get(input)!,c.name])
  }
  const p=props.model.preparation
  const changesRows=p && [...affected.keys()].some(k => p.keys.includes(k) || p.orderBy===k ||
    p.filter?.groups.some(g=>g.terms.some(t=>t.key===k)) || p.steps.some(s=>s.key===k&&s.op==='REQUIRE'))
  return {rules,sources,affected,changesRows}
})
const paths = computed(() => {
  if (!props.library || !field.value) return []
  const releases = new Map([...props.library.history,...(props.library.retained??[]),...props.library.current].map(r=>[key(r),r]))
  const found:string[] = []
  function visit(r:Release|undefined, path:string[], seen:Set<string>) {
    if (!r || seen.has(key(r)) || found.length >= 50 || seen.size >= 24) return
    const spec = r.spec
    if (spec.dataset !== props.id || spec.version !== props.version) return
    const line = [spec.name + ' v' + r.version,...path]
    const filters=predicateKeys(spec)
    for (const k of new Set([spec.field,...filters])) {
      const via=k && lineage.value.affected.get(k)
      if (via && found.length<50) found.push((filters.includes(k)?'筛选 · ':'')+[...via,...line].join(' → '))
    }
    const next = new Set(seen).add(key(r))
    if (spec.left) visit(releases.get(spec.left),line,next)
    if (spec.right) visit(releases.get(spec.right),line,next)
  }
  for (const r of [...props.library.current,...(props.library.retained??[])]) visit(r, [], new Set())
  return [...new Set(found)]
})
function connect(key:string) {
  const from = dragging.value || left.value
  dragging.value = ''
  if (from && props.editor?.main.some(f=>f.key === from)) emit('pair', from, key)
}
</script>

<template>
  <section class="model-map" aria-label="模型关系与字段血缘">
    <header><b>{{ editor ? '可视化关联' : '模型关系与字段血缘' }}</b><span>{{ 1+edges.length+(model.preparation?.append.length??0) }} 张表 · {{ model.fields.length }} 个输出字段</span></header>
    <div v-if="edges.length" class="topology">
      <div class="node fact">
        <small>主表 · {{ sourceName() }}</small><b>{{ model.view }}</b>
        <div v-if="editor" class="keys">
          <button v-for="f in editor.main" :key="f.key" draggable="true" :aria-pressed="left===f.key"
            @click="left=f.key" @dragstart="dragging=left=f.key" @dragend="dragging=''">{{ f.name }} <small>{{ f.key }} · {{ f.type }}</small></button>
        </div>
      </div>
      <div class="peers">
        <div v-for="(edge,i) in edges" :key="i" class="branch">
          <div class="edge">
            <select v-if="editor" :value="edge.kind" :aria-label="'关系图关联方式 '+(i+1)" @change="emit('mode',i,($event.target as HTMLSelectElement).value as 'LEFT'|'INNER')">
              <option value="LEFT">左关联</option><option value="INNER">内关联</option>
            </select>
            <b v-else>{{ edge.kind==='LEFT' ? '左关联' : '内关联' }}</b>
            <small>{{ 'parent' in edge && edge.parent ? '维表 '+edge.parent : '主表' }} → 维表 {{i+1}}</small>
            <span>{{ edge.leftKey || '待选' }} = {{ edge.rightKey || '待选' }}</span>
            <span v-for="pair in edge.more" :key="pair.leftKey">且 {{pair.leftKey}} = {{pair.rightKey}}</span>
          </div>
          <div class="node">
            <small>维表 {{ i+1 }} · {{ sourceName(edge.source) }}</small><b>{{ edge.view }}</b>
            <div class="keys" v-if="editor && i===0">
              <button v-for="f in editor.related" :key="f.key" :aria-pressed="editor.mapping[f.key]===edge.rightKey"
                @dragover.prevent @drop.prevent="connect(editor.mapping[f.key])" @click="connect(editor.mapping[f.key])">
                {{ f.name.replace(/^关联 · /, '') }} <small>{{ editor.mapping[f.key] }} · {{ f.type }}</small>
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>
    <p v-if="editor && edges.length">把主表字段拖到第一张维表的匹配字段，或依次点选两侧字段。{{ left ? '已选主表字段 '+left : '' }}</p>
    <template v-if="field">
      <label>追踪输出字段
        <select :value="field.key" @change="selected=($event.target as HTMLSelectElement).value">
          <option v-for="f in model.fields" :key="f.key" :value="f.key">{{ f.name }} · {{ f.key }}</option>
        </select>
      </label>
      <p v-for="(origin,i) in lineage.sources" :key="i" class="trace">
        {{origin.append?'追加 · ':''}}{{ sourceName(origin.source) }} / {{ origin.view }}.<b>{{ origin.column }}</b> → {{ origin.field.name }} · {{ origin.field.type }}
      </p>
      <p v-for="c in lineage.rules" :key="c.key" class="trace"><b>{{c.name}}</b> = {{formulaText(c,model.fields)}}</p>
      <small v-if="lineage.changesRows">此字段参与行筛选或去重，变更可能影响本版本全部指标。</small>
      <template v-if="library">
        <p v-for="p in paths" :key="p" class="trace">{{ field.name }} → {{ p }}</p>
        <small v-if="!paths.length&&!lineage.changesRows">当前可见的指标中，没有找到使用该字段的计算或筛选。</small>
        <small v-else-if="paths.length">按可见版本追踪计算和筛选，最多展示 50 条路径。</small>
      </template>
    </template>
  </section>
</template>
<style scoped>
.model-map { margin:16px 0; font-size:13px; border-block:1px solid #dae5e3; padding:16px 0; overflow-wrap:anywhere }
header,label { display:flex; gap:12px; align-items:center; flex-wrap:wrap }
header { justify-content:space-between; margin-bottom:12px; border:none; color:#536d7c }
header b { color:#152e43; font-size:16px }
.keys small { display:block; font-size:11px }
small,header span { color:#526b78 }
.topology { display:grid; grid-template-columns:30% 70%; align-items:center; background:var(--wash); padding:12px; margin-bottom:12px; border-radius:8px }
.node { padding:10px; background:white; border:1px solid #cbdcd9; border-radius:7px }
.node b { display:block }
.fact { border-top:3px solid #14725c }
.peers { display:grid; gap:10px }
.branch { display:grid; grid-template-columns:52% 48%; align-items:center }
.edge { display:grid; gap:4px; justify-items:center; text-align:center; color:#116650 }
.edge span { display:block; border-top:1px solid #69a496; margin-top:5px; font-size:12px; padding:3px }
.keys { margin-top:6px; display:grid; max-height:170px; overflow:auto }
.keys button { text-align:left; white-space:normal; overflow-wrap:anywhere; padding:5px; border:0; border-radius:3px; font-size:12px }
.keys button[aria-pressed=true] { background:#dceee9; color:#045745 }
.fact button { cursor:grab }
select { max-width:100%; width:auto; padding:5px }
.trace { overflow-wrap:anywhere; padding-left:10px; border-left:2px solid #68ad9c; margin:7px 0 }
@media(max-width:680px){ .topology,.branch { grid-template-columns:100%; gap:8px } }
</style>
