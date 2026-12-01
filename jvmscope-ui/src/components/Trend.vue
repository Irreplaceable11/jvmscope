<script setup lang="ts">
import { computed } from 'vue'
import { use } from 'echarts/core'
import { LineChart, BarChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent, AriaComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import VChart from 'vue-echarts'
use([LineChart, BarChart, GridComponent, TooltipComponent, LegendComponent, AriaComponent, CanvasRenderer])
const props = defineProps<{
  labels: (number | string)[]
  series: { name: string; values: (number | null)[] }[]
  unit?: string
  bars?: boolean
  title: string
}>()
const option = computed(() => ({
  animation: false,
  color: ['#008879', '#6c64bb', '#c1772c', '#4084b5', '#c86072', '#547642'],
  aria: { enabled: true, label: { description: props.title } },
  textStyle: { fontFamily: 'Inter, system-ui, sans-serif', fontSize: 11 },
  tooltip: { trigger: 'axis', confine: true, renderMode: 'richText' },
  legend: { show: props.series.length > 1, left: 0, top: 0, icon: 'roundRect', itemWidth: 12, itemHeight: 3 },
  grid: { left: 9, right: 19, bottom: 7, top: props.series.length > 1 ? 45 : 25, containLabel: true },
  xAxis: {
    type: 'category',
    boundaryGap: !!props.bars,
    data: props.labels.map((x) =>
      typeof x === 'number'
        ? new Date(x).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit', hour12: false })
        : x
    ),
    axisLine: { lineStyle: { color: '#dce4e5' } },
    axisTick: { show: false },
    axisLabel: { color: '#5a727a', hideOverlap: true },
  },
  yAxis: {
    type: 'value',
    name: props.unit || '',
    nameTextStyle: { color: '#5a727a' },
    splitNumber: 4,
    splitLine: { lineStyle: { color: '#e5ebeb' } },
    axisLabel: { color: '#5a727a' },
  },
  series: props.series.map((s) => ({
    name: s.name,
    type: props.bars ? 'bar' : 'line',
    data: s.values,
    showSymbol: props.labels.length < 3,
    symbolSize: 5,
    barMaxWidth: 32,
    lineStyle: { width: 2 },
    areaStyle: !props.bars && props.series.length === 1 ? { opacity: 0.08 } : undefined,
    itemStyle: props.bars ? { borderRadius: [3, 3, 0, 0] } : undefined,
  })),
}))
</script>
<template>
  <VChart
    v-if="labels.length && series.some((s) => s.values.some((v) => v != null))"
    class="chart"
    :option="option"
    :update-options="{ notMerge: true }"
    autoresize
    role="img"
    :aria-label="title"
  />
  <div v-else class="feedback chart-empty">暂无趋势数据</div>
</template>
