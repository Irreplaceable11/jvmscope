<script setup lang="ts">
import type { Endpoint } from '../model'
import { ms, num, percent, timeQuery, useApp } from '../shared'
import { ChevronRight } from 'lucide-vue-next'
const { app, route } = useApp()
defineProps<{ rows: Endpoint[] }>()
</script>
<template>
  <div class="table-wrap">
    <table>
      <thead>
        <tr>
          <th>端点</th>
          <th>请求数</th>
          <th>QPS</th>
          <th>平均耗时</th>
          <th>P95</th>
          <th>P99</th>
          <th>错误率</th>
          <th></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="r in rows" :key="r.httpMethod + ' ' + r.route">
          <td>
            <RouterLink
              class="route-link"
              :to="{
                name: 'endpoint',
                params: { app },
                query: { ...timeQuery(route.query), method: r.httpMethod, route: r.route },
              }"
              ><span class="method">{{ r.httpMethod }}</span
              ><code>{{ r.route }}</code></RouterLink
            >
          </td>
          <td>{{ num(r.count, 0) }}</td>
          <td>{{ num(r.qps, 2) }}</td>
          <td>{{ ms(r.avgMs) }}</td>
          <td>{{ ms(r.p95) }}</td>
          <td>{{ ms(r.p99) }}</td>
          <td>{{ percent(r.errorRate) }}</td>
          <td><ChevronRight :size="14" /></td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
