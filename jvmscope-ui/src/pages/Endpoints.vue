<script setup lang="ts">
import { computed, ref } from 'vue'
import { Search } from 'lucide-vue-next'
import type { Endpoint } from '../model'
import { useApp, useLoad, windowParams } from '../shared'
import FetchState from '../components/FetchState.vue'
import EndpointsTable from '../components/EndpointsTable.vue'
const { route, get } = useApp(),
  text = ref(''),
  sort = ref<'count' | 'avgMs' | 'p95' | 'errorRate'>('count')
const { data, error, busy, reload } = useLoad((s) =>
  get<Endpoint[]>('/endpoints', s, windowParams(route.query))
)
const shown = computed(() =>
  (data.value || [])
    .filter((x) => (x.httpMethod + ' ' + x.route).toLowerCase().includes(text.value.trim().toLowerCase()))
    .sort((a, b) => b[sort.value] - a[sort.value])
)
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>端点分析</h1>
      <p>按 HTTP 方法与路由模板聚合</p>
    </div>
  </div>
  <section class="panel">
    <div class="toolbar">
      <label class="search"
        ><Search :size="15" /><input
          v-model="text"
          placeholder="搜索方法或路由"
          aria-label="搜索端点" /></label
      ><label
        >排序<select v-model="sort">
          <option value="count">请求数</option>
          <option value="avgMs">平均耗时</option>
          <option value="p95">P95 耗时</option>
          <option value="errorRate">错误率</option>
        </select></label
      >
    </div>
    <FetchState
      :error="error"
      :busy="busy && !data"
      :empty="!shown.length"
      label="没有匹配的端点"
      @retry="reload"
      ><EndpointsTable :rows="shown"
    /></FetchState>
  </section>
</template>
