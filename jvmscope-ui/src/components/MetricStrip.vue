<script setup lang="ts">
import { Activity, Clock3, Gauge, TriangleAlert, Waves } from 'lucide-vue-next'
import type { Stats } from '../model'
import { num } from '../shared'
defineProps<{ stats: Stats }>()
</script>
<template>
  <div class="metrics">
    <article
      v-for="m in [
        { label: '请求速率', value: stats.qps, unit: 'req/s', icon: Activity },
        { label: '平均耗时', value: stats.avgMs, unit: 'ms', icon: Clock3 },
        { label: '错误率', value: stats.errorRate * 100, unit: '%', icon: TriangleAlert },
        { label: 'P95 耗时', value: stats.p95, unit: 'ms', icon: Gauge },
        { label: 'P99 耗时', value: stats.p99, unit: 'ms', icon: Waves },
      ]"
      :key="m.label"
    >
      <div>{{ m.label }}<component :is="m.icon" :size="15" /></div>
      <strong>{{ num(m.value, 2) }}</strong
      ><small>{{ m.unit }}</small>
    </article>
  </div>
</template>
