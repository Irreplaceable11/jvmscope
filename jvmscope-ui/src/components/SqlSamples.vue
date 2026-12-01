<script setup lang="ts">
import type { SlowSql, SqlSample } from '../model'
import { api, appPath, date, ms, timeQuery, useApp, useLoad, windowParams } from '../shared'
import FetchState from './FetchState.vue'
const props = defineProps<{ row: SlowSql }>()
const { app, route } = useApp()
const { data, busy, error, reload } = useLoad((signal) =>
  api
    .post<
      SqlSample[]
    >(appPath(app.value, '/sql/slow/samples'), { dbType: props.row.dbType, sqlTemplate: props.row.sqlTemplate }, { params: windowParams(route.query), signal })
    .then((x) => x.data)
)
</script>
<template>
  <div class="sample-list">
    <h3>执行样例</h3>
    <FetchState
      :busy="busy && !data"
      :error="error"
      :empty="!data?.length"
      label="暂无关联样例"
      @retry="reload"
      ><div v-for="(s, i) in data" :key="i" class="sample">
        <div>
          {{ date(s.timestampMs) }} · {{ s.instanceId }} · {{ ms(s.durationMs) }}
          <RouterLink
            v-if="s.traceId"
            :to="{
              name: 'detail',
              params: { app, instance: s.instanceId, trace: s.traceId },
              query: timeQuery(route.query),
            }"
            >查看请求</RouterLink
          >
        </div>
        <pre>{{ s.sql }}</pre>
        <small>{{ s.dbTarget }}</small>
        <p v-if="s.error" class="error">{{ s.error }}</p>
      </div></FetchState
    >
  </div>
</template>
