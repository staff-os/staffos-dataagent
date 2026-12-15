<script setup lang="ts">
import { ref, computed, onBeforeUnmount, watch } from 'vue'
import QualityEditor from './QualityEditor.vue'
import QualityEvidence from './QualityEvidence.vue'
import { copyPolicy, validPolicy, type Policy, type Evidence } from './quality'
import { api, ApiError } from '../sales'
import type { Definition } from '../data'

const props = defineProps<{ id: string; version: number; model: Definition; quality: boolean }>()
const emit = defineEmits<{ revoked: [] }>()
interface Info {
  revision: number; next?: string; running: boolean; policy: Policy
  service?:{batch:string;expires:string}
  runs: { at:string; success:boolean; automatic:boolean; message:string; loaded?:number; batch?:string; quality?:Evidence }[]
}
const settings = ref<Info>()
const edit = ref<Policy>()
const trial = ref<Evidence>()
watch(edit,()=>trial.value=undefined,{deep:true})
const changed = computed(() => JSON.stringify(edit.value) !== JSON.stringify(settings.value?.policy))
const dates = computed(() => props.model.fields.filter(f => f.role==='TIME' && f.type.toUpperCase()==='DATE'
  && !props.model.relatedFields?.[f.key] && !props.model.join?.extra?.some(a=>Object.hasOwn(a.outputs,f.key))))
const stamp = (s:string) => new Date(s).toLocaleString('zh-CN', {hour12:false})
const target = { id:props.id, version:props.version }
function apply(info:Info) {
  settings.value=info
  edit.value=copyPolicy(info.policy)
}
type State = {
  batch: string | null
  rows: number
  loaded?: number
  fromDate?: string
  expires: string | null
  bytes: number
  buildMillis: number
  summaryRows:number|null; indexes: string[]
}
const state = ref<State>(),
  pending = ref(''),
  problem = ref('')
const now = ref(Date.now())
const tick = setInterval(() => (now.value = Date.now()), 10000)
onBeforeUnmount(() => clearInterval(tick))
async function execute(action: string) {
  if (pending.value) return
  pending.value = action
  problem.value = ''
  try {
    const revision=settings.value?.revision
    trial.value=undefined
    if(action==='checkQuality'){
      trial.value=await api<Evidence>('data/accelerate',{...target,action,revision,policy:edit.value})
      return
    }
    if (action==='savePolicy' || action==='resume') {
      apply(await api<Info>('data/accelerate',{ ...target,action,revision,policy:action==='savePolicy'?edit.value:undefined }))
    } else {
      state.value = await api<State>('data/accelerate', { ...target, action, revision })
      apply(await api<Info>('data/accelerate', { ...target, action:'settings' }))
    }
    now.value = Date.now()
  } catch (e) {
    const code = e instanceof ApiError ? e.status : 0
    if (code===401 || code===403) {
      state.value=undefined
      settings.value=undefined
      emit('revoked')
      return
    }
    problem.value = code===429 ? '另一个快照正在构建，请稍后再试。'
      : code===409 ? '来源、版本或计划已变化，请重新检查状态。'
      : code===400 ? '请核对主表日期、回看天数和质量规则。'
      : '操作未完成，请检查来源和运行记录。'
    if (code===422&&action==='checkQuality') {
      problem.value='试跑前的关联或清洗校验失败，请检查匹配键和类型转换。'
    } else if (code===422) {
      try {
        const info = await api<Info>('data/accelerate',{...target,action:'settings'})
        apply(info)
        problem.value=(info.runs[0]?.message || '数据检查失败')+'，未切换快照。'
      } catch { problem.value='无法读取执行记录，请重新检查状态。' }
    }
  } finally {
    pending.value = ''
  }
}
execute('status')
</script>
<template>
  <section class="acceleration" :aria-busy="!!pending">
    <div class="line">
      <h2>物化加速</h2>
      <div class="controls">
        <button :disabled="!!pending" @click="execute('status')">检查状态</button>
        <button v-if="state?.batch" :disabled="!!pending || !!settings?.next" @click="execute('clear')">清除快照</button>
        <button v-if="settings?.policy.dateField" :disabled="!!pending || changed" @click="execute('incremental')">增量刷新</button>
        <button class="primary" :disabled="!!pending || changed" @click="execute('refresh')">
          {{ pending === 'refresh' ? '正在构建…' : state?.batch ? '刷新快照' : '构建快照' }}
        </button>
      </div>
    </div>
    <p v-if="problem" role="alert">{{ problem }}</p>
    <template v-if="state">
      <b v-if="state.batch && state.expires && Date.parse(state.expires) > now"
        >指标查询使用本人快照 · {{ new Date(state.expires).toLocaleString() }} 到期</b
      >
      <b v-else-if="settings?.service && Date.parse(settings.service.expires)>now">指标查询使用服务快照 · {{settings.service.batch}} · {{stamp(settings.service.expires)}} 到期</b>
      <b v-else>指标查询直接读取源表</b>
      <p v-if="state.batch">
        {{ state.rows.toLocaleString() }} 行 · {{state.summaryRows==null?"明细模式":state.summaryRows+" 组预汇总"}} · {{ (state.bytes / 1048576).toFixed(2) }} MiB · 构建
        {{ state.buildMillis }} ms · 索引 {{ state.indexes.join('、') || '无' }}
      </p>
    </template>
    <p v-if="state?.fromDate">本次从 {{ state.fromDate }} 起重读 {{ state.loaded?.toLocaleString() }} 行，含日期为空的记录。</p>
    <p>快照有效期一小时。无可用个人和服务批次时直接查源表。字段检查与预览始终读取源表。</p>
    <p v-if="settings?.next">下次刷新 {{ stamp(settings.next) }} · 清除快照前请先关闭自动刷新</p>
    <p v-else-if="settings?.policy.minutes">计划已暂停，请重新授权。<button :disabled="!!pending || changed" @click="execute('resume')">恢复计划</button></p>
    <details v-if="edit && settings" class="refresh-plan">
      <summary>刷新计划与质量规则</summary>
      <fieldset :disabled="!!pending">
        <div class="plan-grid">
          <label>自动刷新
            <select v-model="edit.minutes">
              <option :value="0">关闭</option>
              <option v-for="n in [5,15,30]" :key="n" :value="n">每 {{n}} 分钟</option>
            </select>
          </label>
          <label>增量日期
            <select v-model="edit.dateField">
              <option :value="null">全量刷新</option>
              <option v-for="f in dates" :key="f.key" :value="f.key">{{ f.name }}</option>
            </select>
          </label>
          <label v-if="edit.dateField">回看天数
            <input type="number" v-model.number="edit.days" min="1" max="31" />
          </label>
        </div>
        <p v-if="edit.dateField">从旧快照最大日期往前回看 1 至 31 天，含当天。无有效快照时自动全量。窗口外的历史修正和维表变更需全量刷新。</p>
        <p v-else-if="!dates.length">可在主表中选用 DATE 类型时间字段以启用增量刷新。</p>
        <p>自动刷新依赖本人当前会话。会话失效、授权变化或服务重启后，需重新启用。</p>
        <QualityEditor v-if="quality" v-model="edit" :model="model" />
        <QualityEvidence v-if="trial" :report="trial" :model="model" trial />
        <div class="line">
          <button v-if="quality" :disabled="!validPolicy(edit)" @click="execute('checkQuality')">{{pending==='checkQuality'?'试跑中…':'全量试跑规则'}}</button>
          <button class="primary" :disabled="!changed||!validPolicy(edit)" @click="execute('savePolicy')">保存刷新规则</button>
          <button v-if="changed" @click="apply(settings)">撤销修改</button>
          <span v-if="!changed">已生效 · 修订 {{ settings.revision }}</span>
        </div>
      </fieldset>
      <h3>最近执行记录</h3>
      <p v-if="!settings.runs.length">暂无刷新记录</p>
      <div v-for="r in settings.runs" :key="r.at" class="log-row">
        <p :class="{ rejected:!r.success }">
        {{stamp(r.at)}} · {{r.automatic?'定时':'手动'}} · {{r.message}}
        <span v-if="r.success"> · 读取 {{r.loaded?.toLocaleString()}} 行 · {{ r.batch }}</span>
        <span v-else> · 未切换快照</span>
        </p>
        <QualityEvidence v-if="r.quality" :report="r.quality" :model="model" />
      </div>
    </details>
  </section>
</template>
<style scoped>
.refresh-plan { margin-top:14px; border-top:1px solid #cfdedb; padding-top:12px; font-size:13px }
summary { cursor:pointer; color:#116650; font-weight:600 }
fieldset { display:block; margin:14px 0 0; border:none; padding:0; min-width:0 }
.plan-grid { display:grid; grid-template-columns:repeat(auto-fit,minmax(150px,1fr)); gap:12px }
.plan-grid label { display:grid; gap:4px; min-width:0 }
.plan-grid select,.plan-grid input { width:100%; min-width:0 }
.log-row{border-top:1px solid var(--border);margin-top:10px;padding-block:6px}
.rejected { color:#9a3919 }
.acceleration {
  padding: 16px;
  margin-block: 18px;
  background: var(--wash);
  border-radius: 12px;
}
.acceleration p {
  font-size: 13px;
  margin: 8px 0 0;
  overflow-wrap: anywhere;
}
.line {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
</style>
