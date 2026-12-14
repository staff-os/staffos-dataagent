<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount, watch } from 'vue'
import { use, init, type ECharts } from 'echarts/core'
import { BarChart, LineChart, PieChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import { SVGRenderer } from 'echarts/renderers'
import type { Result } from './metrics'

use([BarChart, LineChart, PieChart, GridComponent, TooltipComponent, LegendComponent, SVGRenderer])
const props = defineProps<{ result: Result; kind: string }>()
const emit = defineEmits<{ select: [labels: (string | null)[]] }>()
const host = ref<HTMLDivElement>()
let chart: ECharts | undefined
const observer = new ResizeObserver(() => chart?.resize())
function rows() {
  const all = props.result.rows.slice()
  if (props.kind === 'LINE') all.sort((a, b) => a.labels.join().localeCompare(b.labels.join()))
  return all
}
function render() {
  const records = rows()
  const labels = records.map((r) => r.labels.map((x) => x ?? '空值').join(' / '))
  const unit = props.result.metric.spec.unit
  const scale =
    unit === '分' && records.some((r) => Math.max(Math.abs(r.value ?? 0), Math.abs(r.prior ?? 0)) >= 1000000)
      ? 1000000
      : 1
  const raw = (n: number | null) => (n == null ? null : n / scale)
  const caption = scale > 1 ? '万元' : unit
  const type = props.kind === 'LINE' ? 'line' : 'bar'
  const base = {
    animation: false,
    color: ['#27735a', '#b0c7bd', '#c48a55', '#536c90', '#8b738f'],
    tooltip: {
      renderMode: 'richText',
      confine: true,
      valueFormatter: (v: number) =>
        v == null ? '—' : v.toLocaleString('zh-CN', { maximumFractionDigits: 6 }) + ' ' + caption,
    },
    legend: { bottom: 0, textStyle: { color: '#808a85' } },
  }
  chart?.setOption(
    props.kind === 'PIE'
      ? {
          ...base,
          series: [
            {
              type: 'pie',
              radius: ['42%', '68%'],
              data: records.map((x, i) => ({ name: labels[i], value: raw(x.value) })),
            },
          ],
        }
      : {
          ...base,
          grid: { top: 38, left: 12, bottom: 38, right: 18, containLabel: true },
          xAxis: {
            type: 'category',
            data: labels,
            axisLabel: { color: '#747f79', width: 100, overflow: 'truncate' },
          },
          yAxis: {
            type: 'value',
            name: caption,
            nameTextStyle: { color: '#778395', align: 'left' },
            splitLine: { lineStyle: { color: '#dce4de66' } },
          },
          series: [
            { type, name: '本期', data: records.map((r) => raw(r.value)), barMaxWidth: 44 },
            ...(props.result.prior
              ? [{ type, name: '对比期', data: records.map((r) => raw(r.prior)), barMaxWidth: 44 }]
              : []),
          ],
        },
    true,
  )
}
onMounted(() => {
  chart = init(host.value!, undefined, { renderer: 'svg' })
  chart.on('click', (e) => emit('select', rows()[e.dataIndex].labels))
  observer.observe(host.value!)
  render()
})
watch(() => [props.result, props.kind], render)
onBeforeUnmount(() => {
  observer.disconnect()
  chart?.dispose()
})
</script>

<template><div ref="host" class="visual" :aria-label="result.metric.spec.name + '对比图'"></div></template>
<style scoped>
.visual {
  height: 290px;
  width: 100%;
  min-width: 0;
}
</style>
