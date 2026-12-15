<script setup lang="ts">
import { ref, computed } from 'vue'
import { api, ApiError } from '../sales'
import { charts, type Board, type Tile } from '../boards'
import type { Asset } from '../data'
import { period, type Step } from './study'

const props = defineProps<{ steps: Step[]; path: string[]; title: string }>()
const emit = defineEmits<{ close: []; open: [id: string] }>()
const title = ref(props.title.slice(0, 64))
const saving = ref(false)
const message = ref('')
const tiles = ref(
  props.steps.map((step, i) => {
    const q = step.query
    const entry: Tile = {
      title: props.path[i].slice(0, 64),
      metric: q.metric,
      groups: q.groups,
      time: q.time,
      chart: q.groups.length === 0 ? 'NUMBER' : q.groups.length === 2 ? 'PIVOT' : step.chart,
      window: q.time ? 'FIXED' : 'ALL',
      bounds: { start: q.start, end: q.end, filters: q.filters },
      compare: q.compare ?? 'NONE',
      wide: q.groups.length === 2 || step.chart === 'TABLE',
    }
    return { entry, selected: true, period: period(q), id: i }
  }),
)
const selected = computed(() => tiles.value.filter((t) => t.selected))
function move(i: number, target: number) {
  const [item] = tiles.value.splice(i, 1)
  tiles.value.splice(target, 0, item)
}
async function save() {
  if (saving.value) return
  saving.value = true
  message.value = ''
  try {
    const result = await api<Asset<Board>>('boards/save', {
      revision: 0,
      board: {
        title: title.value.trim(),
        tiles: selected.value.map(({ entry }) =>
          entry.window === 'FIXED'
            ? entry
            : {
                ...entry,
                bounds: { start: null, end: null, filters: entry.bounds?.filters ?? {} },
              },
        ),
      },
    })
    emit('open', result.id)
  } catch (e) {
    message.value =
      e instanceof ApiError && e.status === 409
        ? '部分步骤已超过可用时间，请取消选择后再保存。'
        : '保存失败，请核实编辑权限、标题和各步的授权范围。'
  } finally {
    saving.value = false
  }
}
</script>
<template>
  <div class="shade" @click.self="!saving && emit('close')" @keydown.esc="!saving && emit('close')">
    <form role="dialog" aria-modal="true" aria-label="组合成仪表板" class="editor" @submit.prevent="save">
      <div class="line">
        <h2>组合成仪表板</h2>
        <button type="button" @click="emit('close')" :disabled="saving">关闭</button>
      </div>
      <p>每个组件保留独立的日期和筛选范围。保存时重新取数，之后可在项目空间申请分享。</p>
      <p v-if="message" role="alert">{{ message }}</p>
      <label>仪表板名称<input v-model="title" required maxlength="64" /></label>
      <section v-for="(t, i) in tiles" :key="t.id" class="sheet tile">
        <div class="line">
          <label><input type="checkbox" v-model="t.selected" />步骤 {{ t.id + 1 }} · {{ t.period }}</label>
          <div class="controls">
            <button type="button" :disabled="i === 0" @click="move(i, i - 1)">上移</button>
            <button type="button" :disabled="i === tiles.length - 1" @click="move(i, i + 1)">下移</button>
          </div>
        </div>
        <template v-if="t.selected">
          <label v-if="t.entry.time"
            >日期规则
            <select v-model="t.entry.window" :aria-label="'日期规则 ' + (t.id + 1)">
              <option value="FIXED">固定日期</option>
              <option value="WEEK">上一个完整自然周</option>
              <option value="MONTH">上一个完整自然月</option>
            </select>
          </label>
          <input v-model.trim="t.entry.title" :aria-label="'组件标题 ' + (i + 1)" maxlength="64" required />
          <div class="line">
            <select v-model="t.entry.chart" :aria-label="'组件图表 ' + (i + 1)">
              <option
                v-for="(name, code) in charts"
                :key="code"
                :value="code"
                :disabled="
                  code !== 'TABLE' &&
                  t.entry.groups.length !== (code === 'NUMBER' ? 0 : code === 'PIVOT' ? 2 : 1)
                "
              >
                {{ name }}
              </option>
            </select>
            <span>{{ Object.values(t.entry.bounds!.filters).join(' / ') || '授权范围内全部' }}</span>
            <label><input type="checkbox" v-model="t.entry.wide" />整行显示</label>
          </div>
        </template>
      </section>
      <div class="line">
        <span>已选 {{ selected.length }} 项</span
        ><button class="primary" :disabled="saving || !selected.length || !title.trim()">
          {{ saving ? '正在校验所有组件…' : '创建并打开' }}
        </button>
      </div>
    </form>
  </div>
</template>
<style scoped>
.tile {
  margin: 16px 0;
  padding: 16px;
}
.tile .line {
  margin: 0;
}
.tile > input,
.editor > label > input {
  margin: 12px 0;
  width: 100%;
}
.editor > p {
  margin-bottom: 16px;
}
.editor {
  font-size: 14px;
}
</style>
