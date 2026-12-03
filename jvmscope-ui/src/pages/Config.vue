<script setup lang="ts">
import { ref, watch } from 'vue'
import { Check, Save } from 'lucide-vue-next'
import type { Config } from '../model'
import { api, appPath, message, useApp, useConsole, useLoad } from '../shared'
import FetchState from '../components/FetchState.vue'
const { app, get } = useApp(),
  store = useConsole()
const { data, error, busy, reload } = useLoad((s) => get<Config>('/config', s), false)
const draft = ref<Config>(),
  masked = ref(''),
  excluded = ref(''),
  packages = ref(''),
  saving = ref(false),
  saved = ref(false),
  saveError = ref('')
function populate(c: Config) {
  draft.value = { ...c }
  masked.value = c.maskedKeys.join('\n')
  excluded.value = c.excludePaths.join('\n')
  packages.value = (c.methodPackages || []).join('\n')
}
watch(data, (c) => {
  if (c) populate(c)
})
function list(v: string) {
  return v
    .split(/\r?\n/)
    .map((s) => s.trim())
    .filter(Boolean)
}
async function save() {
  if (!draft.value || saving.value) return
  saving.value = true
  saveError.value = ''
  saved.value = false
  try {
    const update = { ...draft.value, maskedKeys: list(masked.value), excludePaths: list(excluded.value),
      methodPackages: list(packages.value) }
    const res = await api.put<Config>(appPath(app.value, '/config'), update)
    populate(res.data)
    store.intervalSec = res.data.reportIntervalSec
    saved.value = true
  } catch (e) {
    saveError.value = message(e)
  } finally {
    saving.value = false
  }
}
const fields: {
  k:
    | 'reportIntervalSec'
    | 'requestSampleRate'
    | 'slowThresholdMs'
    | 'maxSqlLen'
    | 'maxSqlPerRequest'
    | 'maxBodyBytes'
    | 'maxEndpoints'
  label: string
  min: number
  max: number
  step?: string
}[] = [
  { k: 'reportIntervalSec', label: '上报周期（秒）', min: 1, max: 3600 },
  { k: 'requestSampleRate', label: '正常请求采样率（0–1）', min: 0, max: 1, step: 'any' },
  { k: 'slowThresholdMs', label: '慢请求 / SQL 阈值（ms）', min: 0, max: 3600000 },
  { k: 'maxEndpoints', label: '端点数上限', min: 1, max: 10000 },
  { k: 'maxSqlLen', label: '单条 SQL 最大长度', min: 1, max: 65536 },
  { k: 'maxSqlPerRequest', label: '每请求 SQL 条数上限', min: 0, max: 1000 },
  { k: 'maxBodyBytes', label: '请求体上限（字节）', min: 0, max: 65536 },
]
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>采集配置</h1>
      <p>保存后通过下次上报响应下发给 {{ app }} 的 Agent</p>
    </div>
    <span v-if="draft" class="version">配置版本 {{ draft.version }}</span>
  </div>
  <FetchState :error="error" :busy="busy && !data" @retry="reload"
    ><form v-if="draft" @submit.prevent="save" @input="saved = false">
      <fieldset :disabled="saving" class="config-group">
        <section class="panel">
          <div class="panel-title"><h2>请求采集</h2></div>
          <div class="form-grid">
            <label class="check"><input v-model="draft.enabled" type="checkbox" />启用采集</label
            ><label class="check"><input v-model="draft.captureBody" type="checkbox" />采集文本请求体</label>
            <label v-for="f in fields" :key="f.k"
              >{{ f.label
              }}<input
                type="number"
                v-model.number="draft[f.k]"
                :min="f.min"
                :max="f.max"
                :step="f.step || 1"
                required
            /></label>
          </div>
        </section>
        <section class="panel">
          <div class="panel-title"><h2>业务方法</h2></div>
          <div class="form-grid">
            <label class="check"><input v-model="draft.traceMethods" type="checkbox" />采集业务方法调用</label>
            <label>业务包名<textarea v-model="packages" rows="3" placeholder="com.example.orders"
              :required="draft.traceMethods"></textarea><small>每行一个 Java 包名，包含子包。沿用请求采样率，每个请求最多记录 256 次调用。</small></label>
          </div>
        </section>
        <section class="panel">
          <div class="panel-title"><h2>SQL 记录</h2></div>
          <div class="form-grid">
            <label
              >SQL 模式<select v-model="draft.sqlMode">
                <option value="TEMPLATE">TEMPLATE · 占位符模板</option>
                <option value="REAL">REAL · 含绑定参数</option></select
              ><small>REAL 模式会将驱动可提取的绑定值写入监控数据库。</small></label
            ><label class="check"
              ><input v-model="draft.captureOrphanSql" type="checkbox" />采集无请求上下文的慢 SQL</label
            >
          </div>
        </section>
        <section class="panel">
          <div class="panel-title"><h2>脱敏与排除</h2></div>
          <div class="form-grid">
            <label
              >脱敏参数名<textarea v-model="masked" rows="5"></textarea><small>每行一个参数名。</small></label
            ><label
              >排除路径<textarea v-model="excluded" rows="5"></textarea
              ><small>每行一个路径模式。</small></label
            >
          </div>
        </section>
      </fieldset>
      <div class="config-actions">
        <p v-if="saveError" class="error" role="alert">
          {{ saveError }}
          <button
            type="button"
            class="link-btn"
            @click="() => { saveError = ''; reload() }"
          >
            重新加载
          </button>
        </p>
        <span v-if="saved" class="success" role="status"
          ><Check :size="15" />已保存 · 版本 {{ draft.version }}</span
        ><button class="primary" :disabled="saving">
          <Save :size="16" />{{ saving ? '保存中…' : '保存配置' }}
        </button>
      </div>
    </form></FetchState
  >
</template>
