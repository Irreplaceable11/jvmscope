<script setup lang="ts">
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import type { Instance, JvmPoint } from '../model'
import { date, mib, num, useApp, useLoad, valueOf, windowParams } from '../shared'
import FetchState from '../components/FetchState.vue'
import Trend from '../components/Trend.vue'
const { route, get } = useApp(),
  router = useRouter()
const { data, busy, error, reload } = useLoad(async (s) => {
  const instances = await get<Instance[]>('/instances', s)
  const requested = valueOf(route.query.instance)
  const id =
    instances.find((x) => x.instanceId === requested)?.instanceId ||
    instances.find((x) => x.online)?.instanceId ||
    instances[0]?.instanceId
  const points = id
    ? await get<JvmPoint[]>('/instances/' + encodeURIComponent(id) + '/jvm', s, {
        ...windowParams(route.query),
        limit: 500,
      })
    : []
  return { instances, id, points: points.sort((a, b) => a.timestampMs - b.timestampMs) }
})
const latest = computed(() => data.value?.points.at(-1))
const metrics: { title: string; unit: string; series: [string, (p: JvmPoint) => number | null][] }[] = [
  {
    title: '内存使用',
    unit: 'MiB',
    series: [
      ['堆', (p) => mib(p.heapUsed)],
      ['非堆', (p) => mib(p.nonHeapUsed)],
      ['已提交堆', (p) => mib(p.heapCommitted)],
    ],
  },
  {
    title: 'CPU 使用率',
    unit: '%',
    series: [
      ['进程', (p) => (p.processCpu >= 0 ? p.processCpu * 100 : null)],
      ['系统', (p) => (p.systemCpu >= 0 ? p.systemCpu * 100 : null)],
    ],
  },
  { title: 'GC 频率', unit: '次/s', series: [['回收次数', (p) => p.gcCountPerSec]] },
  { title: 'GC 耗时速率', unit: 'ms/s', series: [['回收耗时', (p) => p.gcTimeMsPerSec]] },
  {
    title: '线程状态',
    unit: '个',
    series: [
      ['存活', (p) => p.threadsLive],
      ['可运行', (p) => p.threads?.runnable],
      ['阻塞', (p) => p.threadsBlocked],
      ['等待', (p) => p.threads?.waiting],
      ['限时等待', (p) => p.threads?.timedWaiting],
      ['死锁', (p) => p.threadsDeadlocked],
    ],
  },
  {
    title: '类加载',
    unit: '个',
    series: [
      ['当前已加载', (p) => p.classesLoaded],
      ['累计加载', (p) => p.classesTotalLoaded],
      ['累计卸载', (p) => p.classesUnloaded],
    ],
  },
  {
    title: '文件描述符',
    unit: '个',
    series: [
      ['已打开', (p) => p.openFds],
      ['上限', (p) => p.maxFds],
    ],
  },
]
function values(fn: (p: JvmPoint) => number | null) {
  return (data.value?.points || []).map((p) => {
    const n = fn(p)
    return n != null && Number.isFinite(n) && n >= 0 ? n : null
  })
}
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>JVM 指标</h1>
      <p>按实例查看虚拟机资源与垃圾回收趋势</p>
    </div>
    <label v-if="data?.instances.length"
      >运行实例<select
        :value="data.id"
        @change="
          router.replace({ query: { ...route.query, instance: ($event.target as HTMLSelectElement).value } })
        "
      >
        <option v-for="i in data.instances" :key="i.instanceId" :value="i.instanceId">
          {{ i.instanceId }}
        </option>
      </select></label
    >
  </div>
  <FetchState :error="error" :busy="busy && !data" :empty="!data?.id" label="尚无实例注册" @retry="reload"
    ><template v-if="data">
      <p v-if="!latest" class="feedback panel">所选时间范围内暂无 JVM 采样点</p>
      <template v-else
        ><div class="metrics jvm-metrics">
          <article
            v-for="[label, n, unit] in [
              ['堆内存', mib(latest.heapUsed), 'MiB'],
              ['存活线程', latest.threadsLive, '个'],
              ['进程 CPU', latest.processCpu >= 0 ? latest.processCpu * 100 : null, '%'],
              ['已加载类', latest.classesLoaded, '个'],
            ] as const"
            :key="label"
          >
            <div>{{ label }}</div>
            <strong>{{ num(n) }}</strong
            ><small>{{ unit }}</small>
          </article>
        </div>
        <div class="chart-grid">
          <section v-for="m in metrics" :key="m.title" class="panel">
            <div class="panel-title">
              <h2>{{ m.title }}</h2>
            </div>
            <Trend
              :title="m.title"
              :unit="m.unit"
              :labels="data.points.map((x) => x.timestampMs)"
              :series="m.series.map(([name, fn]) => ({ name, values: values(fn) }))"
            />
          </section>
        </div>
        <section class="panel">
          <div class="panel-title">
            <h2>内存池</h2>
            <span>{{ date(latest.timestampMs) }} · MiB</span>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>内存池</th>
                  <th>类型</th>
                  <th>已用</th>
                  <th>已提交</th>
                  <th>上限</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="p in latest.pools" :key="p.name">
                  <td>{{ p.name }}</td>
                  <td>{{ p.type }}</td>
                  <td>{{ num(mib(p.used)) }}</td>
                  <td>{{ num(mib(p.committed)) }}</td>
                  <td>{{ num(mib(p.max)) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section></template
      >
    </template></FetchState
  >
</template>
