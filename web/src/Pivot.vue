<script setup lang="ts">
import { computed } from 'vue'
import { fmt, type Result } from './metrics'
const props=defineProps<{result:Result;label:string}>()
const unique=(index:number)=>[...new Set(props.result.rows.map(row=>row.labels[index]))]
const rows=computed(()=>unique(0))
const columns=computed(()=>unique(1))
const matrix=computed(()=>new Map(props.result.rows.map(r=>[JSON.stringify(r.labels),r.value])))
</script>
<template>
  <div class="table"><table>
    <thead><tr><th>{{label}}</th><th v-for="(col,i) in columns" :key="i">{{col??'空值'}}</th></tr></thead>
    <tbody><tr v-for="(row,i) in rows" :key="i"><td>{{row??'空值'}}</td>
      <td v-for="(col,j) in columns" :key="j">{{fmt(matrix.get(JSON.stringify([row,col]))??null)}}</td>
    </tr></tbody>
  </table></div>
</template>
