<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import { api, ApiError } from './sales'
import { charts, place, arrange, fits, type Board, type Box } from './boards'
import { fmt, type Result } from './metrics'
import Visual from './Visual.vue'
import MetricResult from './MetricResult.vue'
import Pivot from './Pivot.vue'

const props = defineProps<{ board: Board; selected: number; preview: boolean; groupLabel: (result: Result) => string }>()
const emit = defineEmits<{ select: [number]; layout: [Box[]] }>()
const grid = ref<HTMLElement>()
const message = ref('')
const busy = ref(false)
const results = ref<Result[]>([])
const zoom = ref('fit')
const history = ref<Box[][]>([])
const future = ref<Box[][]>([])
const boxes = computed(() => props.board.tiles.map((t) => t.box!))
const current = computed(() => boxes.value[props.selected])
const signature = computed(() => JSON.stringify(props.board.tiles.map(({ box, ...tile }) => tile)))
watch(signature, () => {
  results.value = []
  history.value = []
  future.value = []
  gesture.value = undefined
  message.value = ''
})
function snapshot() {
  return boxes.value.map((b) => ({ ...b }))
}
function commit(next: Box[]) {
  if (JSON.stringify(next) === JSON.stringify(boxes.value)) return
  history.value = [...history.value.slice(-29), snapshot()]
  future.value = []
  emit('layout', next)
}
function restore(undo: boolean) {
  const next = (undo ? history : future).value.pop()
  if (!next) return
  ;(undo ? future : history).value.push(snapshot())
  emit('layout', next)
  message.value = ''
}
function update(i: number, changes: Partial<Box>) {
  const next = snapshot()
  const box = { ...next[i], ...changes }
  if (
    !fits(
      box,
      next.filter((_, index) => index !== i),
    )
  ) {
    message.value = '这个位置越界或已被占用，原布局已保留。'
    return
  }
  next[i] = box
  message.value = ''
  commit(next)
}
function tidy() {
  const next = arrange(props.board.tiles).map((b, i) => ({
    ...boxes.value[i],
    x: b.x,
    y: b.y,
    width: b.width,
    height: b.height,
  }))
  commit(next)
  message.value = ''
}
function keydown(e: KeyboardEvent, i: number) {
  if (e.key === 'Escape') {
    gesture.value = undefined
    return
  }
  if (boxes.value[i].locked || !e.key.startsWith('Arrow')) return
  e.preventDefault()
  const dx = e.key === 'ArrowLeft' ? -1 : e.key === 'ArrowRight' ? 1 : 0
  const dy = e.key === 'ArrowUp' ? -1 : e.key === 'ArrowDown' ? 1 : 0
  update(i, delta(boxes.value[i], dx, dy, e.shiftKey))
}
function delta(b: Box, dx: number, dy: number, resize: boolean): Box {
  return resize ? { ...b, width: b.width + dx, height: b.height + dy } : { ...b, x: b.x + dx, y: b.y + dy }
}
const gesture = ref<{
  id: number
  i: number
  x: number
  y: number
  resize: boolean
  candidate: Box
  step: number
}>()
const ghost = computed(() => {
  const drag = gesture.value
  if (!drag) return
  const b = drag.candidate
  return {
    valid: fits(
      b,
      boxes.value.filter((_, i) => drag.i !== i),
    ),
    style: {
      left: (b.x / 24) * 100 + '%',
      top: b.y * 20 + 'px',
      width: (b.width / 24) * 100 + '%',
      height: b.height * 20 + 'px',
    },
  }
})
function begin(e: PointerEvent, i: number, resize = false) {
  if (e.button !== 0 || gesture.value) return
  emit('select', i)
  const b = boxes.value[i]
  if (b.locked) return
  const target = e.currentTarget as HTMLElement
  target.setPointerCapture(e.pointerId)
  gesture.value = {
    id: e.pointerId,
    i,
    x: e.clientX,
    y: e.clientY,
    resize,
    candidate: b,
    step: grid.value!.getBoundingClientRect().width / 24,
  }
}
function move(e: PointerEvent) {
  const g = gesture.value
  if (!g || e.pointerId !== g.id) return
  g.candidate = delta(
    boxes.value[g.i],
    Math.round((e.clientX - g.x) / g.step),
    Math.round((e.clientY - g.y) / 20),
    g.resize,
  )
}
function end(e: PointerEvent) {
  const g = gesture.value
  if (!g || e.pointerId !== g.id) return
  move(e)
  gesture.value = undefined
  update(g.i, g.candidate)
}
function setNumber(e: Event, k: (typeof geometry)[number]) {
  const el = e.target as HTMLInputElement
  const value = el.valueAsNumber
  el.value = String(current.value[k])
  if (Number.isInteger(value)) update(props.selected, { [k]: value })
}
async function previewData() {
  const before = signature.value
  busy.value = true
  message.value = ''
  results.value = []
  try {
    const data = await api<Result[]>('boards/preview', props.board)
    if (before === signature.value) results.value = data
  } catch (e) {
    message.value = e instanceof ApiError ? e.message : '预览失败，请检查配置'
  } finally {
    busy.value = false
  }
}
const geometry = ['x', 'y', 'width', 'height'] as const
const label = { x: '横坐标', y: '纵坐标', width: '宽度', height: '高度' }
</script>
<template>
  <section class="sheet composer" aria-label="画布编辑">
    <div class="controls bar">
      <strong>自由画布</strong>
      <button @click="restore(true)" :disabled="!history.length">撤销布局</button>
      <button @click="restore(false)" :disabled="!future.length">重做布局</button>
      <button @click="tidy" :disabled="boxes.some((b) => b.locked)">自动排列</button>
      <select aria-label="画布视图" v-model="zoom">
        <option value="fit">适应宽度</option>
        <option value="1440px">桌面 · 1440</option>
        <option value="1920px">大屏 · 1920</option>
      </select>
      <button class="primary" v-if="preview" :disabled="busy" @click="previewData">
        {{ busy ? '正在查询…' : '预览数据' }}
      </button>
    </div>
    <p class="hint">拖动标题移动，拖右下角调整大小。选中标题后可用方向键微调，按住 Shift 改尺寸。每行 24 格。</p>
    <div v-if="current" class="inspector">
      <label v-for="k in geometry" :key="k"
        >{{ label[k]
        }}<input type="number" :disabled="current.locked" :value="current[k]" @change="setNumber($event, k)"
      /></label>
      <label
        >强调色<select
          :value="current.accent"
          @change="update(selected, { accent: ($event.target as HTMLSelectElement).value as Box['accent'] })"
        >
          <option
            v-for="(v, k) in { JADE: '松绿', BLUE: '湖蓝', AMBER: '琥珀', SLATE: '石灰' }"
            :key="k"
            :value="k"
          >
            {{ v }}
          </option>
        </select></label
      >
      <label class="annotation"
        >说明<input
          :value="current.note"
          maxlength="140"
          placeholder="指标口径或阅读提示"
          @change="update(selected, { note: ($event.target as HTMLInputElement).value })"
      /></label>
      <button @click="update(selected, { locked: !current.locked })">
        {{ current.locked ? '解锁位置' : '锁定位置' }}
      </button>
    </div>
    <p role="alert" v-if="message">{{ message }}</p>
    <div class="viewport">
      <div
        ref="grid"
        class="surface"
        :style="{ width: zoom === 'fit' ? '100%' : zoom }"
        @pointermove="move"
        @pointerup="end"
        @pointercancel="gesture = undefined"
        @lostpointercapture="gesture = undefined"
      >
        <article
          v-for="(t, i) in board.tiles"
          :key="i"
          :style="place(boxes[i])"
          :class="{ chosen: i === selected }"
          @click="emit('select', i)"
        >
          <button
            class="handle"
            :aria-pressed="i === selected"
            @pointerdown="begin($event, i)"
            @keydown="keydown($event, i)"
            @focus="emit('select', i)"
          >
            {{ i + 1 }} · {{ t.title }} {{ boxes[i].locked ? ' · 已锁定' : '' }}
          </button>
          <small v-if="boxes[i].note">{{ boxes[i].note }}</small>
          <div class="inside">
            <template v-if="results[i]">
              <strong v-if="t.chart === 'NUMBER'">{{
                fmt(results[i].total.value, results[i].metric.spec.unit)
              }}</strong>
              <p v-else-if="!results[i].rows.length">当前条件无数据</p>
              <Pivot v-else-if="t.chart === 'PIVOT'" :result="results[i]" :label="groupLabel(results[i])" />
              <MetricResult
                v-else-if="
                  t.chart === 'TABLE' || (t.chart === 'PIE' && results[i].rows.some((r) => (r.value ?? 0) < 0))
                "
                :result="results[i]"
              />
              <Visual v-else :kind="t.chart" :result="results[i]" />
            </template>
            <div v-else class="placeholder">
              <strong>{{ charts[t.chart] }}</strong>
              <p>{{ t.metric }} · {{ boxes[i].width }} × {{ boxes[i].height }}</p>
            </div>
          </div>
          <button
            v-if="!boxes[i].locked"
            class="resize"
            :aria-label="'调整大小 ' + (i + 1)"
            @pointerdown="begin($event, i, true)"
          >
            ◢
          </button>
        </article>
        <div v-if="ghost" class="ghost" :style="ghost.style" :class="{ invalid: !ghost.valid }"></div>
      </div>
    </div>
  </section>
</template>
<style scoped>
.composer {
  padding: 16px;
  margin: 0 0 20px;
  min-width: 0;
}
.bar,
.inspector {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.bar strong {
  font-size:18px;
  margin:0;
  margin-right: auto;
}
.hint {
  color: #60756d;
  font-size: 13px;
  line-height: 1.7;
}
.inspector label {
  display: grid;
  gap: 5px;
  font-size: 12px;
}
.inspector input[type='number'] {
  width: 76px;
}
.inspector .annotation {
  flex: 1;
  min-width: 160px;
}
.inspector button {
  align-self: end;
}
.viewport {
  overflow: auto;
  max-height: 680px;
  margin-top: 14px;
  border: 1px solid #cddbd6;
  border-radius: 8px;
}
.surface {
  display: grid;
  grid-template-columns: repeat(24, minmax(0, 1fr));
  grid-auto-rows: 20px;
  min-width: 760px;
  position: relative;
  background-color: #f0f5f4;
  background-image:
    linear-gradient(#dce7e4 1px, transparent 1px), linear-gradient(90deg, #dce7e4 1px, transparent 1px);
  background-size: calc(100% / 24) 20px;
  padding-bottom: 180px;
}
article {
  overflow: hidden;
  position: relative;
  margin: 6px;
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  background: white;
  border: 1px solid #d2ddda;
  border-radius: 9px;
  color: #243931;
}
article.chosen {
  outline: 2px solid var(--accent);
  outline-offset: 1px;
}
.handle,
.resize {
  touch-action: none;
  user-select: none;
  border: none;
  border-radius: 0;
  cursor: grab;
  color: var(--accent);
  font-weight: 650;
}
.handle {
  text-align: left;
  border-top: 3px solid var(--accent);
  background: #f9fbfa;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  flex-shrink: 0;
}
.resize {
  position: absolute;
  bottom: 0;
  right: 0;
  cursor: nwse-resize;
  padding: 5px;
  line-height: 1;
}
.inside {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 10px;
}
.inside :deep(.visual) {
  height: 100%;
}
article small {
  padding: 6px 10px;
  overflow-wrap: anywhere;
}
.placeholder {
  display: grid;
  place-content: center;
  text-align: center;
  height: 100%;
  color: #627970;
}
.placeholder strong {font-size:17px;}
.placeholder p {
  font-size: 12px;
}
.ghost {
  box-sizing: border-box;
  position: absolute;
  background: #18856e25;
  border: 2px dashed #18856e;
  pointer-events: none;
  z-index: 2;
}
.invalid {
  background: #c2454525;
  border-color: #c24545;
}
</style>
