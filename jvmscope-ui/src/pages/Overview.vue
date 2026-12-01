<script setup lang="ts">
import { computed, ref } from 'vue'
import { ArrowUpRight, Server } from 'lucide-vue-next'
import type { Overview, Instance, Point } from '../model'
import { date, timeQuery, useApp, useLoad, windowParams } from '../shared'
import FetchState from '../components/FetchState.vue'
import MetricStrip from '../components/MetricStrip.vue'
import Trend from '../components/Trend.vue'
import EndpointsTable from '../components/EndpointsTable.vue'
const { app, route, get } = useApp()
const axis = ref<'qps' | 'latency' | 'errors'>('qps')
const { data, busy, error, reload } = useLoad(async (signal) => {
  const [report, instances] = await Promise.all([
    get<Overview>('/overview', signal, windowParams(route.query)),
    get<Instance[]>('/instances', signal),
  ])
  return { report, instances }
})
const points = computed(() => data.value?.report.trend || [])
function values(field: keyof Pick<Point, 'qps' | 'p95' | 'p99' | 'avgMs' | 'errorRate'>, factor = 1) {
  return points.value.map((x) => (x.count > 0 || field === 'qps' ? x[field] * factor : null))
}
const series = computed(() =>
  axis.value === 'qps'
    ? [{ name: 'QPS', values: values('qps') }]
    : axis.value === 'errors'
      ? [{ name: '错误率', values: values('errorRate', 100) }]
      : [
          { name: '平均耗时', values: values('avgMs') },
          { name: 'P95', values: values('p95') },
          { name: 'P99', values: values('p99') },
        ]
)
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>应用概览</h1>
      <p>{{ app }} 的请求性能与实例状态</p>
    </div>
  </div>
  <FetchState :busy="busy && !data" :error="error" @retry="reload"
    ><template v-if="data">
      <MetricStrip :stats="data.report.summary" />
      <section class="panel">
        <div class="panel-title">
          <h2>请求趋势</h2>
          <div class="tabs" aria-label="趋势指标">
            <button
              v-for="t in [
                { id: 'qps', label: 'QPS' },
                { id: 'latency', label: '耗时' },
                { id: 'errors', label: '错误率' },
              ] as const"
              :key="t.id"
              :class="{ selected: axis === t.id }"
              :aria-pressed="axis === t.id"
              @click="axis = t.id"
            >
              {{ t.label }}
            </button>
          </div>
        </div>
        <Trend
          :title="'请求趋势 · ' + axis"
          :labels="points.map((x) => x.timestampMs)"
          :series="series"
          :unit="axis === 'qps' ? 'req/s' : axis === 'errors' ? '%' : 'ms'"
        />
      </section>
      <section class="panel">
        <div class="panel-title">
          <h2>慢端点</h2>
          <RouterLink :to="{ name: 'endpoints', params: { app }, query: timeQuery(route.query) }"
            >全部端点 <ArrowUpRight :size="14"
          /></RouterLink>
        </div>
        <EndpointsTable v-if="data.report.topSlow.length" :rows="data.report.topSlow" />
        <div v-else class="feedback">暂无端点数据</div>
      </section>
      <section class="panel">
        <div class="panel-title">
          <h2>运行实例</h2>
          <span>{{ data.instances.filter((i) => i.online).length }} / {{ data.instances.length }} 在线</span>
        </div>
        <div v-if="data.instances.length" class="instance-list">
          <RouterLink
            v-for="i in data.instances"
            :key="i.instanceId"
            :to="{
              name: 'jvm',
              params: { app },
              query: { ...timeQuery(route.query), instance: i.instanceId },
            }"
            ><Server :size="19" />
            <div>
              <b>{{ i.instanceId }}</b
              ><small>{{ i.host }} · PID {{ i.pid }} · Java {{ i.jvmVersion }}</small>
            </div>
            <small class="last-seen">{{ date(i.lastSeen) }}</small
            ><span class="status" :class="{ muted: !i.online }"
              ><i></i>{{ i.online ? '在线' : '离线' }}</span
            ></RouterLink
          >
        </div>
        <div v-else class="feedback">尚无实例注册</div>
      </section>
    </template></FetchState
  >
</template>
