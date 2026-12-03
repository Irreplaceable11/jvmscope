<script setup lang="ts">
import { ArrowLeft } from 'lucide-vue-next'
import { computed } from 'vue'
import type { CallNode, Config, Detail } from '../model'
import MethodBranch from '../components/MethodBranch.vue'
import { date, ms, timeQuery, useApp, useLoad } from '../shared'
import FetchState from '../components/FetchState.vue'
const { app, route, get } = useApp()
const { data, error, busy, reload } = useLoad(async (s) => {
  const [detail, config] = await Promise.all([
    get<Detail>(
      '/requests/' +
        encodeURIComponent(String(route.params.instance)) +
        '/' +
        encodeURIComponent(String(route.params.trace)),
      s
    ),
    get<Config>('/config', s),
  ])
  return { detail, mode: config.sqlMode }
}, false)
const methodRoots = computed(() => {
  const roots: CallNode[] = []
  const nodes: CallNode[] = []
  for (const call of data.value?.detail.methodTrace?.calls ?? []) {
    const node: CallNode = { ...call, id: nodes.length + 1, children: [] }
    const parent = nodes[call.parentId - 1]
    if (parent) parent.children.push(node)
    else roots.push(node)
    nodes.push(node)
  }
  return roots
})
function bar(offset: number, duration: number, total: number) {
  const left = Math.max(0, Math.min(100, (offset / Math.max(1, total)) * 100))
  return {
    left: left + '%',
    width: Math.min(100 - left, Math.max(0, (duration / Math.max(1, total)) * 100)) + '%',
  }
}
</script>
<template>
  <RouterLink class="back" :to="{ name: 'requests', params: { app }, query: timeQuery(route.query) }"
    ><ArrowLeft :size="15" />请求追踪</RouterLink
  >
  <div class="page-heading">
    <div>
      <h1>请求详情</h1>
      <p class="mono">Trace {{ route.params.trace }}</p>
    </div>
  </div>
  <FetchState :error="error" :busy="busy && !data" @retry="reload"
    ><template v-if="data"
      ><section class="panel">
        <div class="panel-title">
          <h2>
            <span class="method">{{ data.detail.httpMethod }}</span> <code>{{ data.detail.uri }}</code>
          </h2>
          <span class="status" :class="{ bad: data.detail.status >= 400 }">{{ data.detail.status }}</span>
        </div>
        <dl class="facts">
          <div
            v-for="[label, val] in [
              ['开始时间', date(data.detail.startTimeMs)],
              ['总耗时', ms(data.detail.durationMs)],
              ['路由模板', data.detail.route],
              ['实例', data.detail.instanceId],
              ['线程', data.detail.threadName],
              ['客户端 IP', data.detail.clientIp],
            ]"
            :key="label"
          >
            <dt>{{ label }}</dt>
            <dd>{{ val || '—' }}</dd>
          </div>
        </dl>
        <pre v-if="data.detail.error" class="error">{{ data.detail.error }}</pre>
      </section>
      <section class="panel">
        <div class="panel-title"><h2>请求参数</h2></div>
        <div class="parameters">
          <div
            v-for="[key, params] in [
              ['Query', data.detail.queryParams],
              ['Form', data.detail.formParams],
              ['Path', data.detail.pathParams],
            ] as const"
            :key="key"
          >
            <h3>{{ key }}</h3>
            <dl v-if="Object.keys(params || {}).length">
              <template v-for="(val, k) in params" :key="k"
                ><dt>{{ k }}</dt>
                <dd>{{ val }}</dd></template
              >
            </dl>
            <small v-else>无记录</small>
          </div>
        </div>
        <details class="body-view">
          <summary>请求体 {{ data.detail.bodyTruncated ? '（已截断）' : '' }}</summary>
          <pre>{{ data.detail.body || '无记录' }}</pre>
        </details>
      </section>
      <section class="panel">
        <div class="panel-title">
          <h2>业务方法调用</h2>
          <span v-if="data.detail.methodTrace">{{ data.detail.methodTrace.calls.length }} 次调用</span>
        </div>
        <p v-if="!data.detail.methodTrace" class="note">这次请求没有采集方法明细。</p>
        <p v-else-if="!methodRoots.length" class="note">这次请求已采样，未经过匹配的业务方法。</p>
        <template v-else>
          <p class="note">耗时包含子调用，并行调用的耗时可能重叠。</p>
          <p v-if="data.detail.methodTrace?.truncated" class="note">已达到记录上限，仅展示前 256 次调用。</p>
          <MethodBranch :nodes="methodRoots" />
        </template>
      </section>
      <section class="panel">
        <div class="panel-title">
          <h2>SQL 时间线</h2>
          <span>{{ data.detail.sqls.length }} 条 · 请求耗时 {{ ms(data.detail.durationMs) }}</span>
        </div>
        <p class="note">
          当前应用 SQL 模式为 {{ data.mode }}。<RouterLink
            v-if="data.mode === 'TEMPLATE'"
            :to="{ name: 'config', params: { app } }"
            >在配置页启用绑定值采集</RouterLink
          >
        </p>
        <p v-if="data.detail.sqlOverflow" class="note">
          另有 {{ data.detail.sqlOverflow }} 条 SQL 超过请求记录上限。
        </p>
        <div v-if="!data.detail.sqls.length" class="feedback">该请求没有已记录的 SQL</div>
        <article v-for="(sql, i) in data.detail.sqls" :key="i" class="sql-step">
          <div class="sql-head">
            <b>{{ i + 1 }} · {{ sql.dbType }}</b
            ><span
              >{{ sql.dbTarget || '未知数据库' }} · +{{ ms(sql.offsetMs) }} · {{ ms(sql.durationMs) }}</span
            >
          </div>
          <div class="timeline">
            <i :style="bar(sql.offsetMs, sql.durationMs, data.detail.durationMs)"></i>
          </div>
          <pre>{{ sql.sql || sql.sqlTemplate || '未记录 SQL 文本' }}</pre>
          <p v-if="sql.error" class="error">{{ sql.error }}</p>
          <small v-if="sql.batchSize || sql.affectedRows >= 0"
            >批次 {{ sql.batchSize }} · 影响行数 {{ sql.affectedRows >= 0 ? sql.affectedRows : '—' }}</small
          >
        </article>
      </section>
    </template></FetchState
  >
</template>
