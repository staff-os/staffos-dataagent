<script setup lang="ts">
import { computed, ref } from 'vue'
import type { Policy, Version } from '../data'
import { columns, label, modelCount, type PolicyDirectory } from './policy'

const props = defineProps<{versions:Version[]; limits:PolicyDirectory['limits']}>()
const body = defineModel<Policy>({required:true})
const find = ref('')
const onlySelected = ref(false)
const matches = computed(() => {
  const q = find.value.trim().toLowerCase()
  return props.versions.filter(v => !onlySelected.value || !!count(v))
    .map(v => {
      const all = !q || (v.name+' '+v.ref).toLowerCase().includes(q)
      const fields = all ? v.fields : v.fields.filter(f=>(f.key+' '+f.name).toLowerCase().includes(q))
      return {v,fields,all}
    }).filter(row => row.all || row.fields.length > 0)
})
function count(v:Version) {
  return v.legacy ? (body.value.datasets.includes(v.ref) ? v.fields.length : 0) : body.value.modelFields[v.ref]?.length ?? 0
}
function toggle(ref:string, keys:string[], add:boolean) {
  const chosen = new Set(body.value.modelFields[ref] ?? [])
  for (const k of keys) {
    if (add) chosen.add(k)
    else chosen.delete(k)
  }
  body.value.modelFields[ref] = [...chosen]
}
</script>

<template>
  <section class="grant-fields">
    <h3>行范围与周报</h3>
    <p>区域和渠道共同限定可见记录。每项至少选一个。</p>
    <div class="sets">
      <fieldset v-for="(caption,key) in columns" :key="key">
        <legend>{{caption}}</legend>
        <div class="picks">
          <label v-for="v in limits[key]" :key="v">
            <input type="checkbox" v-model="body[key]" :value="v" />{{label(key,v)}}
          </label>
        </div>
      </fieldset>
    </div>
    <div class="line">
      <h3>模型与字段</h3>
      <span>已选 {{modelCount(body)}} 个版本</span>
    </div>
    <p>按版本独立授权。选择新版不会替换旧版。账本等旧版明细须开放全部周报指标和分组。</p>
    <div class="finder">
      <input v-model="find" type="search" placeholder="搜索模型名、版本或字段" aria-label="搜索授权字段" />
      <label><input type="checkbox" v-model="onlySelected" />只看已选版本</label>
    </div>
    <p v-if="!matches.length">暂无匹配的可授权版本。</p>
    <section class="model" v-for="{v,fields,all} of matches" :key="v.ref">
      <div class="line">
        <b>{{v.name}} <small>v{{v.ref.split('@').at(-1)}}</small></b>
        <span v-if="!v.legacy">{{count(v)}} / {{v.fields.length}} 个字段</span>
        <label v-else><input type="checkbox" v-model="body.datasets" :value="v.ref" />开放全部明细字段</label>
      </div>
      <template v-if="!v.legacy">
        <div class="tools">
          <button type="button" @click="toggle(v.ref,fields.map(f=>f.key),true)">{{all?'选择本版全部字段':'选择匹配字段'}}</button>
          <button type="button" @click="toggle(v.ref,fields.map(f=>f.key),false)">{{all?'清空本版':'清空匹配字段'}}</button>
        </div>
        <div class="fields">
          <label v-for="f of fields" :key="f.key">
            <input type="checkbox" :checked="body.modelFields[v.ref]?.includes(f.key)"
              @change="toggle(v.ref,[f.key],($event.target as HTMLInputElement).checked)" />
            <span>{{f.name}}<small>{{f.key}} · {{f.type}}</small></span>
          </label>
        </div>
      </template>
    </section>
  </section>
</template>

<style scoped>
.grant-fields {min-width:0;overflow-wrap:anywhere}
h3 {font-size:16px;margin:1rem 0 .3rem}
.sets {display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px;margin-top:.75rem}
fieldset,.model {border:1px solid #dce4ea;border-radius:8px;padding:.65rem .85rem;min-width:0}
legend,.line b {font-weight:600;font-size:14px;color:#263b4c}
.fields {display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:.7rem}
.picks,.finder,.tools {display:flex;gap:.65rem;flex-wrap:wrap}
label {display:flex;align-items:center;gap:.4rem;font-size:14px;min-width:0;cursor:pointer}
.fields label {align-items:start}
input[type=checkbox] {flex:none;width:15px;height:15px;accent-color:#166756;margin:2px 0}
.finder {margin:.85rem 0;align-items:center}
.finder input[type=search] {flex:1 1 230px;border:1px solid #d4dfe6;border-radius:6px;padding:7px 10px}
.line>span,small {color:#60717d;font-size:12px}
.fields small {display:block}
.model {margin-bottom:.7rem}
.tools {margin:.55rem 0 .8rem}
.tools button {font-size:12px;padding:4px 9px}
@media(max-width:650px){.sets,.fields {grid-template-columns:minmax(0,1fr)}}
</style>
