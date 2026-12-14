<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { use, init, type ECharts } from 'echarts/core'
import { BarChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { SVGRenderer } from 'echarts/renderers'
import { value, type Analysis } from './sales'

use([BarChart, GridComponent, TooltipComponent, SVGRenderer])
const props = defineProps<{ data: Analysis }>()
const emit = defineEmits<{ drill: [label: string] }>()
const host = ref<HTMLDivElement>()
let chart: ECharts | undefined
const resize = new ResizeObserver(() => chart?.resize())

function render() {
  const { rows, plan } = props.data
  chart?.setOption({
    animation: false,
    grid: { top: 12, left: 80, right: 70, bottom: 28 },
    tooltip: { trigger: 'axis', renderMode: 'richText', confine: true },
    xAxis: { type: 'value', axisLabel: { color: '#777972' }, splitLine: { lineStyle: { color: '#efefec' } } },
    yAxis: { type: 'category', inverse: true, data: rows.map(r => r.label), axisTick: { show: false },
      axisLine: { show: false }, axisLabel: { color: '#373932', fontSize: 14, margin: 10, width: 65, overflow: 'truncate' } },
    series: (['current', 'previous'] as const).map((key, index) => ({
      type: 'bar',
      name: index ? '前一周' : '上周',
      barWidth: 17, barGap: '40%',
      itemStyle: { color: index ? '#d1d9d4' : '#396552', borderRadius: 3 },
      label: { show: true, position: 'right', color: '#484e47', distance: 9 },
      data: rows.map(r => value(r[key], plan.metric) / 1_000_000),
    })),
  }, true)
}
onMounted(() => {
  chart = init(host.value!, undefined, { renderer: 'svg' })
  chart.on('click', p => emit('drill', p.name))
  resize.observe(host.value!)
  render()
})
watch(() => props.data, render)
onBeforeUnmount(() => { resize.disconnect(); chart?.dispose() })
</script>

<template>
  <div ref="host" class="chart" :style="{height: Math.max(205, data.rows.length * 57 + 45) + 'px'}" role="img" aria-label="两周金额对比，具体数字见下方明细表"></div>
</template>
