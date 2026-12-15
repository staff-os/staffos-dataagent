<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import type { Field, Pair } from '../data'
import { family } from './catalog'

const props = defineProps<{ left: Field[]; right: Field[]; firstLeft: string; firstRight: string; same?: boolean }>()
const more = defineModel<Pair[]>({default:()=>[]})
const a = ref(''), b = ref('')
const remaining = computed(()=>props.left.filter(f=>f.key!==props.firstLeft&&!more.value.some(p=>p.leftKey===f.key)))
const candidates = computed(()=>{
  const l = remaining.value.find(f=>f.key===a.value)
  return props.right.filter(f=>f.key!==props.firstRight && !more.value.some(p=>p.rightKey===f.key) && l &&
    (props.same ? f.type===l.type : family(l.type) && family(l.type)===family(f.type)))
})
watch(()=>[props.firstLeft,props.firstRight],()=>{a.value=b.value=''})
function append() {
  if (!candidates.value.some(f=>f.key===b.value)) return
  more.value=[...more.value,{leftKey:a.value,rightKey:b.value}]
  a.value=b.value=''
}
</script>
<template>
  <div class="pairs">
    <div class="pair" v-for="(pair,i) in more" :key="i">
      <span>且 {{pair.leftKey}} = {{pair.rightKey}}</span>
      <button @click="more=more.filter((_,n)=>n!==i)">移除此条件</button>
    </div>
    <details v-if="firstLeft && firstRight && more.length<3">
      <summary>添加组合条件 · 已选 {{ 1+more.length }} / 4</summary>
      <p>所有条件都满足才算匹配。右表按整个组合检查唯一性。</p>
      <div class="pair">
        <select v-model="a" aria-label="组合左字段" @change="b=''">
          <option value="">上游字段</option>
          <option v-for="f in remaining" :key="f.key" :value="f.key">{{f.name}} · {{f.key}}</option>
        </select>
        <span>=</span>
        <select v-model="b" aria-label="组合右字段" :disabled="!a">
          <option value="">匹配字段</option>
          <option v-for="f in candidates" :key="f.key" :value="f.key">{{f.name}} · {{f.key}}</option>
        </select>
        <button @click="append" :disabled="!a||!b">加入条件</button>
      </div>
    </details>
  </div>
</template>
<style scoped>
.pairs { font-size:13px; min-width:0; color:#304d60 }
.pair { display:flex; align-items:center; flex-wrap:wrap; gap:8px; margin:8px 0 }
.pair select { flex:1; min-width:130px; max-width:100% }
summary { cursor:pointer; color:#096553; font-weight:600 }
</style>
