<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ChevronDown, ChevronRight } from 'lucide-vue-next'
import type { SlowSql } from '../model'
import { ms, num, useApp, useLoad, windowParams } from '../shared'
import FetchState from '../components/FetchState.vue'
import SqlSamples from '../components/SqlSamples.vue'
const { route, get } = useApp(),
  router = useRouter(),
  expanded = ref('')
const top = computed(() =>
  [10, 20, 50, 100].includes(Number(route.query.top)) ? Number(route.query.top) : 20
)
const { data, error, busy, reload } = useLoad((s) =>
  get<SlowSql[]>('/sql/slow', s, { ...windowParams(route.query), top: top.value })
)
const key = (r: SlowSql) => JSON.stringify([r.dbType, r.sqlTemplate])
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>慢 SQL</h1>
      <p>已记录的 SQL 按数据库类型与模板聚合，按平均执行耗时排序</p>
    </div>
    <label
      >显示<select
        aria-label="显示数量"
        :value="top"
        @change="
          router.replace({ query: { ...route.query, top: ($event.target as HTMLSelectElement).value } })
        "
      >
        <option v-for="n in [10, 20, 50, 100]" :value="n" :key="n">前 {{ n }} 条</option>
      </select></label
    >
  </div>
  <section class="panel">
    <div class="panel-title"><h2>SQL 模板排行</h2></div>
    <FetchState :error="error" :busy="busy && !data" :empty="!data?.length" @retry="reload"
      ><div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>数据库 / SQL 模板</th>
              <th>次数</th>
              <th>平均耗时</th>
              <th>最大耗时</th>
            </tr>
          </thead>
          <tbody>
            <template v-for="r in data" :key="key(r)"
              ><tr>
                <td>
                  <button
                    class="sql-expand"
                    :aria-expanded="expanded === key(r)"
                    @click="expanded = expanded === key(r) ? '' : key(r)"
                  >
                    <component :is="expanded === key(r) ? ChevronDown : ChevronRight" :size="15" /><span
                      ><small>{{ r.dbType }}</small
                      ><code>{{ r.sqlTemplate }}</code></span
                    >
                  </button>
                </td>
                <td>{{ num(r.count, 0) }}</td>
                <td>{{ ms(r.avgMs) }}</td>
                <td>{{ ms(r.maxMs) }}</td>
              </tr>
              <tr v-if="expanded === key(r)">
                <td colspan="4"><SqlSamples :row="r" /></td></tr
            ></template>
          </tbody>
        </table></div
    ></FetchState>
  </section>
</template>
