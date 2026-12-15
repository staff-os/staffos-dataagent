<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import type { Asset, Directory, Source } from '../data'
import { api, ApiError } from '../sales'

type Kind = 'TEXT' | 'NUMBER' | 'DATE'
type Choice = { key: string, name: string, kind: Kind, include: boolean }
interface Profile {
  original: string
  inferred: Kind
  choice: Choice
  counts?: { blanks: number, numbers: number, dates: number, text: number }
  incompatible: number
}
interface Preview {
  sheets: string[]
  columns: Profile[]
  rows: number
  errors: number
  samples: { row: number, cells: string[] }[]
  issues: { row: number, column: number, message: string }[]
  proof?: string
}

const props = defineProps<{ name: string, engine: string, scope: Directory['importScope'] }>()
const emit = defineEmits<{done: [text:string], revoked: [], pending: [value:boolean]}>()
const kinds = { TEXT: '文本', NUMBER: '数值', DATE: '日期' }
const file = ref<File>()
const region = ref(''), channel = ref(''), sheet = ref(1), header = ref(1)
const busy = ref(false), error = ref(''), stale = ref(false)
const preview = ref<Preview>()
const sheets = ref<string[]>([])
const kept = computed(() => preview.value?.columns.filter(c => c.choice.include).length ?? 0)
const ready = computed(() => file.value && props.name.trim() && region.value && channel.value
  && Number.isInteger(header.value) && header.value >= 1 && header.value <= 50
  && Number.isInteger(sheet.value) && sheet.value > 0 && !busy.value)
let alive = true
onBeforeUnmount(() => { alive = false })

function select(event: Event) {
  const el = event.target as HTMLInputElement
  const input = el.files?.[0]
  file.value = undefined
  sheets.value = []
  sheet.value = header.value = 1
  reset()
  if (!input) return
  if (input.size > 2 * 1024 * 1024 || !input.size) {
    el.value = ''
    error.value = '请选择非空且不超过 2 MiB 的文件。'
    return
  }
  file.value = input
}
function reset() {
  preview.value = undefined
  stale.value = false
  error.value = ''
}
function invalidate() {
  if (preview.value) stale.value = true
  error.value = ''
}
watch([sheet, header], reset, { flush: 'sync' })
watch([region, channel, () => props.name], invalidate, { flush: 'sync' })

async function submit(commit: boolean) {
  const current = preview.value
  if (!ready.value || !file.value || (commit && (!current?.proof || stale.value))) return
  const form = new FormData()
  form.set('file', file.value)
  form.set('engine', props.engine)
  form.set('name', props.name.trim())
  form.set('region', region.value)
  form.set('channel', channel.value)
  form.set('header', String(header.value))
  form.set('sheet', String(sheet.value))
  form.set('action', commit ? 'confirm' : 'preview')
  if (current?.columns.length) form.set('layout', JSON.stringify(current.columns.map(c => c.choice)))
  if (commit && current?.proof) form.set('proof', current.proof)
  busy.value = true
  emit('pending', true)
  error.value = ''
  let done = ''
  try {
    if (commit) {
      const saved = await api<Asset<Source>>('data/import', form)
      done = '已导入「' + saved.body.name + '」，可从授权视图进入建模。'
    } else {
      const result = await api<Preview>('data/import', form)
      if (!alive) return
      sheets.value = result.sheets
      preview.value = result
      stale.value = false
    }
  } catch (e) {
    if (!alive) return
    const code = e instanceof ApiError ? e.status : 0
    invalidate()
    if (code === 401 || code === 403) {
      reset()
      emit('revoked')
    } else {
      error.value = code === 409 ? '预检已过期、配置已变化或文件连接已达上限。请先核对数据连接，再重新预检。'
        : code === 413 ? '上传过大，请缩小文件。'
        : code === 429 ? '上传服务繁忙，请稍后重试。'
        : code === 400 ? '无法读取所选文件或列配置，请核对来源和文件格式。'
        : commit ? '未能确认保存结果。请先刷新连接列表，避免重复导入。' : '预检服务不可用，请稍后重试。'
    }
  } finally {
    if (alive) {
      busy.value = false
      emit('pending', false)
      if (done) emit('done', done)
    }
  }
}
</script>

<template>
  <section class="file-intake" aria-label="文件导入" :aria-busy="busy">
    <div class="select-file">
      <label>选择文件<input type="file" :accept="engine === 'EXCEL' ? '.xlsx' : '.csv'" @change="select" /></label>
      <label v-if="engine === 'EXCEL' && sheets.length">工作表
        <select v-model.number="sheet" aria-label="工作表">
          <option v-for="(title, i) in sheets" :key="i" :value="i + 1">{{ i + 1 }} · {{ title }}</option>
        </select>
      </label>
      <label v-else-if="engine === 'EXCEL'">工作表序号<input type="number" v-model.number="sheet" min="1" /></label>
      <label>标题行<input type="number" v-model.number="header" min="1" max="50" /></label>
      <label>数据区域<select v-model="region">
        <option value="">选择区域</option><option v-for="v in scope.regions" :key="v">{{ v }}</option>
      </select></label>
      <label>数据渠道<select v-model="channel">
        <option value="">选择渠道</option><option v-for="v in scope.channels" :key="v">{{ v }}</option>
      </select></label>
    </div>
    <p>{{ engine === 'EXCEL' ? 'XLSX，预检后可按名称切换工作表，公式须转为值' : 'UTF-8 CSV，逗号分隔，按记录编号' }}。最多 2 MiB、10,000 行、48 列。标题须在前 50 行内。整份数据归入所选区域和渠道。</p>
    <div class="control">
      <button type="button" :disabled="!ready" @click="submit(false)">{{ preview ? '重新预检' : '预检文件' }}</button>
      <span v-if="busy" role="status">正在核验文件与授权…</span>
      <span v-else-if="stale" role="status">设置已修改，请重新预检。</span>
      <span v-else-if="preview?.proof" class="ok" role="status">校验通过 · 10 分钟内确认，尚未保存</span>
    </div>
    <p role="alert" v-if="error">{{ error }}</p>
    <template v-if="preview">
      <div class="issues" v-if="preview.errors && !stale" role="alert">
        <strong>发现 {{ preview.errors }} 处问题{{ preview.errors > 20 ? '，仅列前 20 处' : '' }}</strong>
        <ul>
          <li v-for="(issue, i) in preview.issues" :key="i">
            <span v-if="issue.row">第 {{ issue.row }} 行</span>
            <span v-if="issue.column">第 {{ issue.column }} 列</span> {{ issue.message }}
          </li>
        </ul>
      </div>
      <template v-if="preview.columns.length">
        <header>
          <strong>{{ preview.rows.toLocaleString() }} 行数据 · 保留 {{ kept }} / {{ preview.columns.length }} 列</strong>
          <button type="button" @click="reset">重置列设置</button>
        </header>
        <div class="file-grid">
          <table aria-label="导入列设置">
            <thead><tr><th>保留</th><th>原始列 / 自动类型</th><th>业务名称</th><th>导入类型</th></tr></thead>
            <tbody>
              <tr v-for="(col, i) in preview.columns" :key="col.choice.key" :class="{skip:!col.choice.include}">
                <td><input type="checkbox" v-model="col.choice.include" :aria-label="'保留第'+(i+1)+'列'" @change="invalidate"/></td>
                <td>{{ col.original }} · {{ kinds[col.inferred] }}
                  <small v-if="col.counts">空 {{ col.counts.blanks }} · 数 {{ col.counts.numbers }} · 日期 {{ col.counts.dates }} · 文 {{ col.counts.text }}</small>
                </td>
                <td><input v-model="col.choice.name" :disabled="!col.choice.include" maxlength="64"
                  :aria-label="'第'+(i+1)+'列业务名称'" @input="invalidate"/></td>
                <td>
                  <select v-model="col.choice.kind" :disabled="!col.choice.include" :aria-label="'第'+(i+1)+'列导入类型'" @change="invalidate">
                    <option v-for="(text, k) in kinds" :key="k" :value="k">{{ text }}</option>
                  </select>
                  <small class="warn" v-if="!stale && col.incompatible">{{ col.incompatible }} 个不兼容</small>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <details v-if="preview.samples.length" open>
          <summary>原文件样本 · 前 {{ preview.samples.length }} 行，每格最多 80 字</summary>
          <div class="file-grid">
            <table aria-label="原文件样本">
              <thead><tr><th>行</th><th v-for="c in preview.columns" :key="c.choice.key">{{ c.original }}</th></tr></thead>
              <tbody><tr v-for="r in preview.samples" :key="r.row">
                <td>{{ r.row }}</td><td v-for="(value, i) in r.cells" :key="i">{{ value || '—' }}</td>
              </tr></tbody>
            </table>
          </div>
        </details>
        <footer>
          <span>仅保留选中列，空值保留为空。前导零编号请选文本。</span>
          <button type="button" class="primary" :disabled="!ready || stale || !preview.proof" @click="submit(true)">导入并保存</button>
        </footer>
      </template>
    </template>
  </section>
</template>

<style scoped>
.file-intake { display:grid; gap:14px; min-width:0; font-size:14px; }
.select-file { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px 18px; }
.select-file label { display:grid; gap:6px; min-width:0; }
.select-file label:first-child { grid-column:1/-1; }
.select-file select { width:100%; min-width:0; }
p,small,footer { color:var(--muted); font-size:13px; line-height:1.6; margin:0; }
small { display:block; font-size:12px; }
header,footer,.control { display:flex; align-items:center; flex-wrap:wrap; gap:10px; justify-content:space-between; }
.control { justify-content:flex-start; }
.control [role=status] { margin:0; padding:9px 12px; border-radius:6px; }
.file-intake strong { font-size:15px; line-height:1.4; letter-spacing:normal; margin:0; }
.file-intake header { background:none; border:none; }
@media (min-width:680px) {.select-file:not(:has([aria-label="工作表"])):has(> label:nth-child(4):last-child) {grid-template-columns:1fr 1fr 1fr;} }
.ok,summary { color:var(--accent); }
summary { cursor:pointer; padding-block:6px; }
.issues, .warn, p[role=alert] { color:#994216; }
.issues { border-left:3px solid currentColor; padding:10px 12px; background:var(--wash); }
ul { max-height:120px; margin:8px 0 0; overflow:auto; padding-left:22px; }
li { line-height:1.6; }
.file-grid { overflow:auto; max-height:310px; border:1px solid var(--border); border-radius:8px; }
.file-grid table { width:100%; font-size:13px; min-width:420px; }
.file-grid th { position:sticky; top:0; z-index:1; background:var(--wash); }
.file-grid th,.file-grid td { text-align:left; padding:8px; max-width:210px; overflow-wrap:anywhere; white-space:normal; }
.file-grid th:first-child { width:50px; }
.file-grid td input[type=checkbox] { accent-color:var(--accent); }
.file-grid tr.skip { background:var(--wash); color:var(--muted); }
:global(.dark) .file-intake :is(.issues,.warn,p[role=alert]) { color:#ffbb8b; }
@media (max-width:500px) {.select-file {grid-template-columns:1fr;} }
</style>
