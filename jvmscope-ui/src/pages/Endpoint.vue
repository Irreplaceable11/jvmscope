<script setup lang="ts">
import { computed } from 'vue'
import { ArrowLeft } from 'lucide-vue-next'
import type { Config, Endpoint, Point, RequestRow } from '../model'
import { ms, timeQuery, useApp, useLoad, valueOf, windowParams } from '../shared'
import FetchState from '../components/FetchState.vue'
import MetricStrip from '../components/MetricStrip.vue'
import RequestsTable from '../components/RequestsTable.vue'
import Trend from '../components/Trend.vue'
const { app, route, get } = useApp()
const method = computed(() => valueOf(route.query.method)),
  path = computed(() => valueOf(route.query.route))
const bounds = [
  '≤1',
  '≤5',
  '≤10',
  '≤25',
  '≤50',
  '≤100',
  '≤250',
  '≤500',
  '≤1k',
  '≤2.5k',
  '≤5k',
  '≤10k',
  '>10k',
]
const { data, busy, error, reload } = useLoad(async (signal) => {
  const range = windowParams(route.query),
    params = { ...range, method: method.value, route: path.value }
  const [endpoints, trend, config] = await Promise.all([
    get<Endpoint[]>('/endpoints', signal, range),
    get<Point[]>('/endpoints/trend', signal, params),
    get<Config>('/config', signal),
  ])
  const recent = await get<RequestRow[]>('/requests', signal, {
    ...params,
    minMs: config.slowThresholdMs,
    limit: 10,
  })
  return {
    summary: endpoints.find((x) => x.httpMethod === method.value && x.route === path.value),
    trend,
    recent,
    threshold: config.slowThresholdMs,
  }
})
</script>
<template>
  <RouterLink class="back" :to="{ name: 'endpoints', params: { app }, query: timeQuery(route.query) }"
    ><ArrowLeft :size="15" />端点分析</RouterLink
  >
  <div class="page-heading">
    <div>
      <h1 class="route-title">
        <span class="method">{{ method }}</span
        >{{ path || '端点详情' }}
      </h1>
    </div>
  </div>
  <FetchState :busy="busy && !data" :error="error" @retry="reload"
    ><template v-if="data">
      <MetricStrip v-if="data.summary" :stats="data.summary" />
      <section class="panel">
        <div class="panel-title"><h2>耗时趋势</h2></div>
        <Trend
          title="端点耗时趋势"
          unit="ms"
          :labels="data.trend.map((x) => x.timestampMs)"
          :series="[
            { name: 'P95', values: data.trend.map((x) => (x.count ? x.p95 : null)) },
            { name: 'P99', values: data.trend.map((x) => (x.count ? x.p99 : null)) },
          ]"
        />
      </section>
      <section class="panel">
        <div class="panel-title">
          <h2>耗时分布</h2>
          <span>分桶上界 · ms</span>
        </div>
        <Trend
          title="耗时直方图"
          bars
          unit="请求数"
          :labels="data.summary ? bounds : []"
          :series="[{ name: '请求数', values: data.summary?.buckets || [] }]"
        />
      </section>
      <section class="panel">
        <div class="panel-title">
          <h2>最近慢请求</h2>
          <span>耗时 ≥ {{ ms(data.threshold) }}</span>
        </div>
        <RequestsTable v-if="data.recent.length" :rows="data.recent" />
        <div v-else class="feedback">所选范围内没有慢请求明细</div>
      </section>
    </template></FetchState
  >
</template>
