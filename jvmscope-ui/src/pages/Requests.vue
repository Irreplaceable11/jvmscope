<script setup lang="ts">
import { computed, reactive, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ChevronLeft, ChevronRight, Search } from 'lucide-vue-next'
import type { RequestRow } from '../model'
import { useApp, useLoad, windowParams, valueOf } from '../shared'
import RequestsTable from '../components/RequestsTable.vue'
import FetchState from '../components/FetchState.vue'
const { route, get } = useApp(),
  router = useRouter(),
  limit = 25
const filters = reactive({ keyword: '', route: '', status: '', minMs: '' })
watch(
  () => route.query,
  (q) => {
    for (const k of Object.keys(filters) as (keyof typeof filters)[]) filters[k] = valueOf(q[k])
  },
  { immediate: true }
)
const page = computed(() => Math.max(1, Number.parseInt(valueOf(route.query.page)) || 1))
const { data, error, busy, reload } = useLoad((signal) =>
  get<RequestRow[]>('/requests', signal, {
    ...windowParams(route.query),
    limit,
    page: page.value,
    ...Object.fromEntries(
      Object.keys(filters)
        .filter((k) => valueOf(route.query[k]))
        .map((k) => [k, valueOf(route.query[k])])
    ),
  })
)
function apply() {
  router.replace({
    query: {
      ...route.query,
      page: undefined,
      ...Object.fromEntries(Object.entries(filters).map(([k, v]) => [k, String(v).trim() || undefined])),
    },
  })
}
function reset() {
  Object.assign(filters, { keyword: '', route: '', status: '', minMs: '' })
  apply()
}
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>请求追踪</h1>
      <p>查询已采样的请求明细与关联 SQL</p>
    </div>
  </div>
  <section class="panel">
    <form class="filters" @submit.prevent="apply">
      <label>关键词<input v-model="filters.keyword" maxlength="512" placeholder="URI 或路由" /></label
      ><label>端点模板<input v-model="filters.route" placeholder="/orders/{id}" /></label
      ><label
        >状态码<input
          v-model="filters.status"
          inputmode="numeric"
          pattern="[1-5][0-9]{2}"
          placeholder="全部" /></label
      ><label
        >最小耗时（ms）<input
          v-model="filters.minMs"
          type="number"
          min="0"
          step="any"
          placeholder="0" /></label
      ><button class="primary"><Search :size="15" />查询</button
      ><button class="link-btn" type="button" @click="reset">清空</button>
    </form>
    <FetchState
      :error="error"
      :busy="busy && !data"
      :empty="!data?.length"
      label="没有匹配的请求明细"
      @retry="reload"
      ><RequestsTable :rows="data || []"
    /></FetchState>
    <div class="pagination">
      <span>第 {{ page }} 页 · 每页 {{ limit }} 条</span
      ><button
        class="outline"
        :disabled="page === 1"
        @click="router.replace({ query: { ...route.query, page: String(page - 1) } })"
      >
        <ChevronLeft :size="14" />上一页</button
      ><button
        class="outline"
        :disabled="!data || data.length < limit"
        @click="router.replace({ query: { ...route.query, page: String(page + 1) } })"
      >
        下一页<ChevronRight :size="14" />
      </button>
    </div>
  </section>
</template>
