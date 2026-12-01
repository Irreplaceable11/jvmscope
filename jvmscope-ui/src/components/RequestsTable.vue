<script setup lang="ts">
import type { RequestRow } from '../model'
import { date, ms, timeQuery, useApp } from '../shared'
const { app, route } = useApp()
defineProps<{ rows: RequestRow[] }>()
</script>
<template>
  <div class="table-wrap">
    <table>
      <thead>
        <tr>
          <th>开始时间</th>
          <th>请求</th>
          <th>状态</th>
          <th>耗时</th>
          <th>SQL 数</th>
          <th>实例</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="r in rows" :key="JSON.stringify([r.instanceId, r.traceId])">
          <td>{{ date(r.startTimeMs) }}</td>
          <td>
            <RouterLink
              class="route-link"
              :to="{
                name: 'detail',
                params: { app, instance: r.instanceId, trace: r.traceId },
                query: timeQuery(route.query),
              }"
              ><span class="method">{{ r.httpMethod }}</span
              ><code>{{ r.uri }}</code></RouterLink
            >
          </td>
          <td>
            <span class="status" :class="{ bad: r.status >= 400 }">{{ r.status }}</span>
          </td>
          <td>{{ ms(r.durationMs) }}</td>
          <td>{{ r.sqlCount }}</td>
          <td>{{ r.instanceId }}</td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
