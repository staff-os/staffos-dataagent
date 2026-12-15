<script setup lang="ts">
import { computed } from 'vue'
import type { Definition } from '../data'
import { emptyRules, validPolicy, type Policy } from './quality'

const props=defineProps<{model:Definition}>()
const policy=defineModel<Policy>({required:true})
const rules=computed(()=>policy.value.quality)
const dates=computed(()=>props.model.fields.filter(f=>f.role==='TIME'&&f.type.toUpperCase()==='DATE'))
const numbers=computed(()=>props.model.fields.filter(f=>f.role==='MEASURE'))
function eligible(index:number){
  return props.model.fields.filter(f=>!policy.value.required.includes(f.key)
    && !rules.value?.coverage.some((c,i)=>i!==index&&c.field===f.key))
}
function addCoverage(){
  const first=eligible(-1)[0]
  if(first)rules.value?.coverage.push({field:first.key,maxMissing:5})
}
</script>
<template>
  <section class="quality-rules">
    <h3>新快照生效条件</h3>
    <div class="limits">
      <label>最少行数<input type="number" v-model.number="policy.minRows" min="0" max="1000000"/></label>
      <label>非空唯一键
        <select v-model="policy.uniqueField" :disabled="!!rules?.key.length">
          <option :value="null">不限制</option>
          <option v-for="f in model.fields" :key="f.key" :value="f.key">{{f.name}}</option>
        </select>
      </label>
    </div>
    <p>必填字段 · 仅检查 NULL，最多选择 16 项</p>
    <div class="boxes">
      <label v-for="f in model.fields" :key="f.key">
        <input type="checkbox" v-model="policy.required" :value="f.key"
          :disabled="(policy.required.length>=16&&!policy.required.includes(f.key))||rules?.coverage.some(c=>c.field===f.key)"/>{{f.name}}
      </label>
    </div>
    <label class="enable"><input type="checkbox" :checked="!!rules" @change="policy.quality=rules?null:emptyRules()" />配置组合键、缺失率和波动规则</label>
    <div v-if="rules" class="advanced">
      <strong>组合唯一键</strong>
      <p>{{policy.uniqueField?'先将非空唯一键设为不限制。':'可选 2 至 6 列。任一列为空或整组重复时，拦截本批数据。'}}</p>
      <div class="boxes">
        <label v-for="f in model.fields" :key="f.key">
          <input type="checkbox" v-model="rules.key" :value="f.key"
            :disabled="!!policy.uniqueField||(rules.key.length>=6&&!rules.key.includes(f.key))"/>{{f.name}}
        </label>
      </div>
      <p v-if="rules.key.length===1" class="invalid">请再选一列，或取消勾选并使用单列唯一键。</p>
      <strong>字段缺失率</strong>
      <p>按空值数除以总行数计算。已设为必填的字段无需重复配置。</p>
      <div v-for="(c,i) in rules.coverage" :key="i" class="limits">
        <label>检查字段<select v-model="c.field">
          <option v-for="f in eligible(i)" :key="f.key" :value="f.key">{{f.name}}</option>
        </select></label>
        <label>最高缺失率（%）<input type="number" min="0" max="100" step="0.01" v-model.number="c.maxMissing"/></label>
        <button @click="rules.coverage.splice(i,1)">移除条件</button>
      </div>
      <button @click="addCoverage" :disabled="rules.coverage.length>=8||!eligible(-1).length">添加缺失率规则</button>
      <strong>新鲜度与变化</strong>
      <label class="toggle" v-if="dates.length"><input type="checkbox" :checked="!!rules.freshness"
        @change="rules.freshness=rules.freshness?null:{field:dates[0].key,maxDays:1}"/>检查最新业务日</label>
      <p v-else>模型没有 DATE 类型的时间字段，不能检查新鲜度。</p>
      <div v-if="rules.freshness" class="limits">
        <label>业务日期<select v-model="rules.freshness.field">
          <option v-for="f in dates" :key="f.key" :value="f.key">{{f.name}}</option>
        </select></label>
        <label>最多滞后天数<input type="number" v-model.number="rules.freshness.maxDays" min="0" max="3660"/></label>
      </div>
      <p v-if="rules.freshness">按北京时间计算。最新日期为空、超过滞后天数或晚于今天时拦截。</p>
      <label class="toggle"><input type="checkbox" :checked="rules.maxRowChange!=null"
        @change="rules.maxRowChange=rules.maxRowChange==null?20:null"/>检查行数波动</label>
      <div v-if="rules.maxRowChange!=null" class="limits">
        <label>行数变化上限（%）<input type="number" min="0" max="10000" step="0.01" v-model.number="rules.maxRowChange" /></label>
      </div>
      <label class="toggle" v-if="numbers.length"><input type="checkbox" :checked="!!rules.drift"
        @change="rules.drift=rules.drift?null:{field:numbers[0].key,maxChange:20}"/>检查度量合计波动</label>
      <div v-if="rules.drift" class="limits">
        <label>求和字段<select v-model="rules.drift.field">
          <option v-for="f in numbers" :key="f.key" :value="f.key">{{f.name}}</option>
        </select></label>
        <label>合计变化上限（%）<input type="number" v-model.number="rules.drift.maxChange" min="0" max="10000" step="0.01"/></label>
      </div>
      <p v-if="rules.maxRowChange!=null||rules.drift">按上次合格批次计算增减幅度。没有可比值时先建立基线。基线为零时，仅允许保持为零。</p>
    </div>
    <p v-if="!validPolicy(policy)" class="invalid">请检查行数、组合键、天数和比例范围。百分比最多保留两位小数。</p>
  </section>
</template>
<style scoped>
.quality-rules{font-size:13px;display:block;margin:14px 0;min-width:0}
h3{font-size:14px;margin:10px 0}
p{line-height:1.6;margin:7px 0;color:var(--muted)}
.limits,.boxes{display:flex;flex-wrap:wrap;gap:8px 16px;align-items:flex-end;margin:8px 0}
.limits label{display:grid;gap:5px;flex:1 1 190px;max-width:360px;min-width:0}
.limits input,select{min-width:0;width:100%}
.boxes label,.toggle,.enable{display:flex;align-items:center;gap:6px;cursor:pointer;min-height:28px}
.quality-rules label input[type=checkbox]{width:16px;height:16px;min-height:16px;flex:0 0 16px;margin:0;accent-color:var(--accent)}
.quality-rules .toggle,.quality-rules .enable{justify-content:flex-start}
.enable{font-weight:600;color:var(--accent);margin-top:12px}
.advanced{border-left:2px solid var(--border);padding:0 14px;margin-top:8px}
.advanced strong{display:block;color:var(--text);font-size:14px;font-weight:600;margin:14px 0 6px}
.invalid{color:#9b391c}
:global(.dark) .quality-rules .invalid{color:#ffb299}
</style>
