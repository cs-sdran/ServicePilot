<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { init, use, type ECharts } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { LineChart, PieChart, BarChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import { useSession } from './state'
use([CanvasRenderer, LineChart, PieChart, BarChart, GridComponent, TooltipComponent, LegendComponent])
const props = defineProps<{
  title: string
  kind: 'line' | 'pie' | 'bar'
  values: (number | null)[]
  names: string[]
  unit: string
}>()
const box = ref<HTMLElement>()
const session = useSession()
let chart: ECharts | undefined
const observer = new ResizeObserver(() => chart?.resize())
function draw() {
  const color = session.dark ? '#bbcbd5' : '#66778a'
  const pie = props.kind === 'pie'
  chart?.setOption(
    {
      animationDuration: 350,
      color: ['#0d9f91', '#5776db', '#f4ae53', '#a688da', '#88a3af'],
      tooltip: {
        trigger: pie ? 'item' : 'axis',
        renderMode: 'richText',
        valueFormatter: (v: number) => (v == null ? '—' : v + props.unit),
      },
      grid: { left: 48, right: 20, top: 16, bottom: 32 },
      ...(pie
        ? { legend: { bottom: 0, textStyle: { color } } }
        : {
            xAxis: {
              type: 'category',
              data: props.names,
              axisLabel: { color },
              axisLine: { show: false },
              axisTick: { show: false },
            },
            yAxis: {
              type: 'value',
              axisLabel: { color },
              splitLine: { lineStyle: { color: '#94a3b830', type: 'dashed' } },
            },
          }),
      series: [
        pie
          ? {
              type: 'pie',
              radius: ['47%', '73%'],
              center: ['50%', '43%'],
              label: { show: false },
              padAngle: 3,
              data: props.names.map((name, i) => ({ name, value: props.values[i] })),
            }
          : {
              type: props.kind,
              data: props.values,
              smooth: 0.25,
              barMaxWidth: 24,
              symbolSize: 7,
              itemStyle: { borderRadius: [5, 5, 0, 0] },
              lineStyle: { width: 3 },
              areaStyle: { opacity: 0.09 },
            },
      ],
    },
    true,
  )
}
onMounted(() => {
  chart = init(box.value!)
  observer.observe(box.value!)
  draw()
})
watch(() => [props.values, props.names, session.dark], draw)
onBeforeUnmount(() => {
  observer.disconnect()
  chart?.dispose()
})
</script>
<template>
  <div
    ref="box"
    class="chart"
    role="img"
    :aria-label="title + ' ' + names.map((n, i) => n + ' ' + (values[i] ?? '无数据')).join('，')"
  ></div>
</template>
