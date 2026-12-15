<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, ApiError } from '../sales'
import type { Asset, Dataset, Definition, Directory, Field, ModelImpact } from '../data'
import { hasChanges } from './catalog'

interface Part { kind:'MAIN'|'JOIN'|'APPEND'; position:number; source:string; view:string }
interface Choice { field:Field; uses:string[]; options:string[]; suggestion?:string }
interface Inspection { schema:string; outline:{original:Part;target:Part;available:Field[];required:Choice[]} }
interface Observed { rows:number; missing:Record<string,number>; sums:Record<string,string>; at:string }
interface Trial { before:Observed; after:Observed; renamed:Record<string,string>; impact:ModelImpact; proof:string }

const props=defineProps<{ item:Asset<Dataset>; directory:Directory }>()
const emit=defineEmits<{ done:[message:string]; revoked:[] }>()
const selected=ref(0), source=ref(''), view=ref(''), error=ref(''), waiting=ref(false)
const confirmed=ref(false), onlyChanged=ref(false)
const check=ref<Inspection>(), report=ref<Trial>()
const mapping=ref<Record<string,string>>({})
const model=computed(()=>props.item.body.published!)
const blocked=computed(()=>props.item.body.submittedBy!=null||!!props.item.body.rollback||hasChanges(props.item))
const names={MAIN:'主表', JOIN:'维表', APPEND:'追加表'}
function parts(d:Definition) {
  const list:Part[]=[{kind:'MAIN', position:0, source:d.source, view:d.view}]
  if (d.join) {
    const arms=[d.join,...(d.join.extra??[])]
    arms.forEach((a,i)=>list.push({kind:'JOIN', position:i+1, source:a.source??d.source, view:a.view}))
  }
  d.preparation?.append.forEach((a,i)=>list.push({kind:'APPEND', position:i+1, source:a.source, view:a.view}))
  return list
}
const choices=computed(()=>parts(model.value))
const current=computed(()=>choices.value[selected.value]!)
const sources=computed(()=>props.directory.sources.filter(s=>!s.body.disabled && s.body.binding!=='ledger'))
function title(id:string) { return props.directory.sources.find(s=>s.id===id)?.body.name??'不可用' }
const views=computed(()=>props.directory.bindings.find(b=>b.key===sources.value.find(s=>s.id===source.value)?.body.binding)?.views
  .filter(v=>!(source.value===current.value.source && v===current.value.view))??[])
const required=computed(()=>check.value?.outline.required??[])
const unmatched=computed(()=>required.value.filter(c=>!c.options.includes(mapping.value[c.field.key]??'')))
const duplicates=computed(()=>{
  const keys=Object.values(mapping.value).filter(Boolean)
  return new Set(keys.filter((k,i)=>keys.indexOf(k)!==i))
})
const spare=computed(()=>check.value?.outline.available.filter(f=>!Object.values(mapping.value).includes(f.key))??[])
const ready=computed(()=>!!check.value && !unmatched.value.length && !duplicates.value.size)
const comparisons=computed(()=>{
  const trial=report.value
  if (!trial) return []
  return model.value.fields.map(f=>{
    const next=Object.hasOwn(trial.renamed,f.key)?trial.renamed[f.key]!:f.key
    const a=trial.before.sums[f.key], b=trial.after.sums[next]
    const missingA=trial.before.missing[f.key], missingB=trial.after.missing[next]
    return {f,next,a,b,missingA,missingB,changed:next!==f.key||a!==b||missingA!==missingB}
  })
})

function resetReport() {
  report.value=undefined
  confirmed.value=false
  onlyChanged.value=false
  error.value=''
}
function reset() {
  check.value=undefined
  mapping.value={}
  resetReport()
}
watch([selected,source],()=>{view.value='';reset()},{flush:'sync'})
watch(view,reset,{flush:'sync'})
watch(mapping,resetReport,{deep:true,flush:'sync'})

async function submit(action:'inspectMigration'|'trialMigration'|'applyMigration') {
  if (blocked.value || waiting.value || !view.value || !source.value) return
  if (action==='inspectMigration') reset()
  if (action==='trialMigration') resetReport()
  const target={...current.value,source:source.value,view:view.value}
  const migration={target, schema:check.value?.schema, mapping:check.value?{...mapping.value}:undefined, proof:report.value?.proof}
  const body={action,migration,id:props.item.id,revision:props.item.revision,version:props.item.body.version}
  waiting.value=true
  error.value=''
  try {
    if (action==='inspectMigration') {
      check.value=await api<Inspection>('data/manage',body)
      mapping.value=Object.fromEntries(required.value.map(c=>[c.field.key,c.suggestion??'']))
    } else if (action==='trialMigration') {
      report.value=await api<Trial>('data/manage',body)
    } else if (confirmed.value && report.value) {
      await api('data/manage',body)
      reset()
      emit('done',model.value.name+' 的来源迁移草稿已保存。请编辑核对并提交复核，当前发布版和权限未变。')
    }
  } catch (e) {
    const code=e instanceof ApiError?e.status:0
    if (code===403||code===401) { emit('revoked'); return }
    if (code===409) reset()
    error.value=code===409?'模型、授权、输入或试算结果已变化，或预检已过期。请刷新并重新检查。'
      :code===400?'请核对匹配键、列类型和来源。每个目标列只能使用一次。同库的多级关联需要分开配置。'
      :code===413?'列数或数据规模超过处理上限，请先在来源视图中缩小范围。'
      :code===422?'关联键重复或数据转换失败，请先核对新来源。'
      :code===429?'当前试算繁忙，请稍后重试。':'未完成，请检查原连接和目标连接是否可用。'
  } finally {
    waiting.value=false
  }
}
</script>
<template>
  <details class="migration">
    <summary>迁移来源 <small>替换一张表，保留业务配置</small></summary>
    <p v-if="blocked">当前有未发布改动或正在复核，请先处理已有草稿。</p>
    <fieldset v-else :disabled="waiting">
      <p>从 v{{item.body.version}} 创建新草稿。更新 Excel 或 CSV 时，先将新文件导入为独立连接。原模型、历史快照和使用中的指标保持原样。</p>
      <div class="pick">
        <label>要替换的表
          <select v-model="selected">
            <option v-for="(p,i) in choices" :value="i" :key="i">{{names[p.kind]}}{{p.position||''}} · {{title(p.source)}} / {{p.view}}</option>
          </select>
        </label>
        <label>目标连接
          <select v-model="source" aria-label="迁移目标连接">
            <option value="">请选择</option>
            <option v-for="s in sources" :key="s.id" :value="s.id">{{s.body.name}}</option>
          </select>
        </label>
        <label>目标视图
          <select v-model="view" aria-label="迁移目标视图" :disabled="!source">
            <option value="">{{source&&!views.length?'没有其他视图':'请选择'}}</option>
            <option v-for="v in views" :key="v">{{v}}</option>
          </select>
        </label>
        <button type="button" :disabled="!view" @click="submit('inspectMigration')">匹配字段</button>
      </div>
      <template v-if="check">
        <h3>字段匹配 <small>已选 {{required.length-unmatched.length}} / {{required.length}} 列</small></h3>
        <p>数据库按同名列匹配，涉及文件时按来源表头匹配。仅列出类型兼容的选项，请逐项核对名称、单位和业务含义。区域和渠道沿用新来源的权限字段。</p>
        <div v-if="required.length" class="table">
          <table>
            <thead><tr><th>原始列</th><th>当前用途</th><th>对应的目标列</th><th>检查结果</th></tr></thead>
            <tbody>
              <tr v-for="c in required" :key="c.field.key">
                <td><b>{{c.field.name}}</b><small>{{c.field.key}} · {{c.field.type}}</small></td>
                <td>{{c.uses.join('、')}}</td>
                <td>
                  <select v-model="mapping[c.field.key]" :disabled="!c.options.length" :aria-label="'迁移映射 '+c.field.key">
                    <option value="">{{c.options.length?'请选择':'没有兼容列'}}</option>
                    <option v-for="f in check.outline.available.filter(f=>c.options.includes(f.key))" :key="f.key" :value="f.key">{{f.name}} · {{f.key}} · {{f.type}}</option>
                  </select>
                </td>
                <td>
                  <b v-if="!mapping[c.field.key]" class="warning">未匹配</b>
                  <b v-else-if="duplicates.has(mapping[c.field.key]!)" class="warning">重复占用</b>
                  <span v-else>{{mapping[c.field.key]===c.suggestion?'同名匹配':'手动匹配'}}</span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-if="spare.length">未使用的目标列 {{spare.length}} 个，{{spare.slice(0,8).map(f=>f.name).join('、')}}{{spare.length>8?'…':''}}。不会自动加入模型。</p>
        <p v-if="!ready" class="warning">请补齐缺失列并解除重复映射，或选择其他视图。</p>
        <button type="button" :disabled="!ready" @click="submit('trialMigration')">试算新旧来源</button>
      </template>
      <section v-if="report" aria-label="迁移试算结果">
        <h3>授权范围内的行数 {{report.before.rows}} → {{report.after.rows}}</h3>
        <p>按当前用户的可见范围分别直读两个来源。合计只展示数值度量，逐笔比率等不可加项请单独核实。数据持续变化时，建议使用固定批次。</p>
        <label class="tick"><input type="checkbox" v-model="onlyChanged" />只看键名、空值数或合计变化</label>
        <div class="table">
          <table>
            <thead><tr><th>输出字段</th><th>原列 → 新列</th><th>空值行数</th><th>原合计</th><th>新合计</th></tr></thead>
            <tbody>
              <tr v-for="c in comparisons.filter(c=>!onlyChanged||c.changed)" :key="c.f.key">
                <td>{{c.f.name}}</td>
                <td>{{c.f.key}}{{c.f.key===c.next?'':' → '+c.next}}</td>
                <td>{{c.missingA}} → {{c.missingB}}</td>
                <td>{{c.a??'—'}}</td><td :class="{difference:c.a!==c.b}">{{c.b??'—'}}</td>
              </tr>
              <tr v-if="onlyChanged&&!comparisons.some(c=>c.changed)"><td colspan="5">没有检测到上述变化。行数及合计一致仍需核对业务含义。</td></tr>
            </tbody>
          </table>
        </div>
        <p>原版本保留 {{report.impact.metrics}} 个指标版本、{{report.impact.studies}} 份分析、{{report.impact.boards}} 张看板、{{report.impact.subscriptions}} 个订阅和 {{report.impact.policies}} 条授权。新版本发布后需要单独授权。</p>
        <label class="tick"><input type="checkbox" v-model="confirmed" />已核对映射、单位与结果，仅生成迁移草稿</label>
        <button type="button" class="primary" :disabled="!confirmed" @click="submit('applyMigration')">生成迁移草稿</button>
        <p>10 分钟内有效。生成前会重新核对版本、结构、引用和试算统计，未通过时请重新匹配。</p>
      </section>
      <p v-if="waiting" role="status">正在核对来源，请稍候…</p>
      <p v-if="error" role="alert">{{error}}</p>
    </fieldset>
  </details>
</template>
<style scoped>
.migration{border-bottom:1px solid var(--border);padding:0 0 14px;margin-bottom:16px;min-width:0;overflow-wrap:anywhere}
summary{font-weight:600;cursor:pointer}
small{font-size:12px;color:var(--muted);font-weight:400;margin-left:8px}
h3{font-size:15px;margin:16px 0 4px}
fieldset{border:none;min-width:0;margin:0;padding:0}
p{line-height:1.75;margin:8px 0}
.pick,.tick{display:flex;flex-wrap:wrap;align-items:end;gap:10px;margin:12px 0}
.pick label{display:grid;gap:5px;flex:1;min-width:min(100%,170px);font-size:13px}
.pick label:first-child{flex:1.35}
.migration .tick{align-items:center;justify-content:flex-start;font-size:14px;gap:5px;flex-wrap:nowrap}
.migration .tick input[type=checkbox]{width:15px;height:15px;min-width:0;flex:none;margin:0 4px 0 0}
.migration .table td,.migration .table th{padding:10px 12px}
.migration section{border-bottom:none}
.table{overflow:auto;max-height:330px;border:1px solid var(--border);border-radius:6px;margin-block:10px}
table{width:100%;font-size:13px}
th{position:sticky;top:0;background:var(--wash);z-index:1;white-space:nowrap}
td small{display:block;margin:0}
select{width:100%;max-width:100%;min-width:0}
td select{min-width:170px;max-width:340px}
.difference{font-weight:bold;color:var(--accent)}
.warning,[role="alert"]{color:#a33b04}
section{margin-top:14px;border-top:1px solid var(--border)}
</style>
