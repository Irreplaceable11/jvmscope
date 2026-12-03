<script setup lang="ts">
import { computed, ref, onMounted } from 'vue'
import { NModal } from 'naive-ui'
import { ArrowUpRight, Box, Plus, KeyRound, Trash2, Copy, Check, Search } from 'lucide-vue-next'
import { api, appPath, message, useConsole } from '../shared'
const store = useConsole()
const filter = ref(''),
  modal = ref<'create' | 'rotate' | 'delete' | 'token' | 'loading' | null>(null),
  target = ref(''),
  input = ref(''),
  token = ref(''),
  error = ref(''),
  busy = ref(false),
  copied = ref<'token' | 'command' | null>(null),
  endpoint = ref(''),
  tls = ref(false)
const commandToken = computed(() => /^[a-zA-Z0-9_.-]+$/.test(token.value) ? token.value : 'YOUR_TOKEN')
const command = computed(() => {
  const address = endpoint.value.trim()
  const parts = /^([a-zA-Z0-9.-]+|\[[a-fA-F0-9:]+\]):([0-9]{1,5})$/.exec(address)
  if (!parts || Number(parts[2]) < 1 || Number(parts[2]) > 65535) return ''
  return `java "-javaagent:./jvmscope-agent/jvmscope-agent.jar=server=${address};app=${target.value};token=${commandToken.value}${tls.value ? ';tls=true' : ''}" -jar app.jar`
})
const shown = computed(() =>
  store.apps.filter((a) => a.id.toLowerCase().includes(filter.value.trim().toLowerCase()))
)
onMounted(() =>
  store.loadApps().catch((e) => {
    error.value = message(e)
  })
)
function show(mode: 'create' | 'rotate' | 'delete' | 'loading', id = '') {
  modal.value = mode
  target.value = id
  input.value = ''
  error.value = ''
  copied.value = null
}
function displaySetup(data: { id: string; token: string; grpcPort: number; tls: boolean }) {
  target.value = data.id
  token.value = data.token
  endpoint.value = window.location.hostname + ':' + data.grpcPort
  tls.value = data.tls
  modal.value = 'token'
}
async function viewSetup(id: string) {
  show('loading', id)
  busy.value = true
  try {
    displaySetup((await api.get(appPath(id, '/agent-setup'))).data)
  } catch (e) {
    modal.value = null
    error.value = message(e)
  } finally {
    busy.value = false
  }
}
function close() {
  if (!busy.value) {
    modal.value = null
    token.value = ''
    error.value = ''
  }
}
async function submit() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    if (modal.value === 'delete') {
      await api.delete(appPath(target.value, ''))
      modal.value = null
    } else {
      const res =
        modal.value === 'create'
          ? await api.post('/apps', { id: input.value.trim() })
          : await api.post(appPath(target.value, '/token/rotate'))
      displaySetup(res.data)
    }
    await store.loadApps()
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}
async function copy(kind: 'token' | 'command') {
  try {
    await navigator.clipboard.writeText(kind === 'token' ? token.value : command.value)
    copied.value = kind
  } catch {
    error.value = '请选中文本后手动复制。'
  }
}
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>应用管理</h1>
      <p>{{ store.apps.length }} 个已接入应用</p>
    </div>
    <button class="primary" @click="show('create')"><Plus :size="16" />创建应用</button>
  </div>
  <p v-if="error && !modal" class="error" role="alert">{{ error }}</p>
  <label class="search"
    ><Search :size="16" /><input v-model="filter" aria-label="搜索应用" placeholder="搜索应用名称"
  /></label>
  <div v-if="shown.length" class="app-grid">
    <article v-for="a in shown" :key="a.id" class="app-card">
      <div class="card-top">
        <span class="app-icon"><Box :size="22" /></span
        ><span class="status" :class="{ muted: !a.onlineCount }"
          ><i></i>{{ a.onlineCount ? '在线' : '离线' }}</span
        >
      </div>
      <RouterLink :to="{ name: 'overview', params: { app: a.id }, query: { range: '15m' } }" class="app-link"
        >{{ a.id }} <ArrowUpRight :size="17"
      /></RouterLink>
      <p>
        在线实例 <b>{{ a.onlineCount }} / {{ a.instanceCount }}</b>
      </p>
      <div class="card-actions">
        <button class="link-btn" @click="viewSetup(a.id)">接入信息</button>
        <button class="link-btn" @click="show('rotate', a.id)"><KeyRound :size="14" />轮换凭据</button
        ><button class="icon-btn" :aria-label="'删除 ' + a.id" @click="show('delete', a.id)">
          <Trash2 :size="15" />
        </button>
      </div>
    </article>
  </div>
  <div v-else class="panel feedback">
    {{ store.apps.length ? '没有匹配的应用' : '尚未接入应用，可创建应用获取 Agent 上报凭据。' }}
  </div>
  <NModal
    :show="!!modal"
    :mask-closable="!busy"
    :close-on-esc="!busy"
    @update:show="
      (v) => {
        if (!v) close()
      }
    "
  >
    <div class="modal" role="dialog" aria-modal="true" aria-labelledby="dialog-title">
      <h2 id="dialog-title">
        {{
          { create: '创建应用', rotate: '轮换上报凭据', delete: '删除应用', token: '接入 Java 应用', loading: '接入 Java 应用' }[
            modal || 'create'
          ]
        }}
      </h2>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <p v-if="modal === 'loading'" role="status">正在读取接入信息…</p>
      <template v-else-if="modal === 'token'"
        ><p>应用：{{ target }}</p>
        <label>上报凭据<textarea readonly :value="token" /></label>
        <button class="link-btn" @click="copy('token')">
          <Copy :size="15" />{{ copied === 'token' ? '已复制凭据' : '复制凭据' }}
        </button>
        <p><a href="/api/agent/download" download>下载 Agent（ZIP）</a>，解压到业务启动目录下的
          <code>jvmscope-agent/</code>，保留其中的 <code>lib/</code>。</p>
        <label>gRPC 上报地址<input v-model.trim="endpoint" @input="copied = null" />
          <small>填写业务机器可访问的主机名和端口。</small></label>
        <p v-if="!command" class="error">地址格式为主机名:端口，例如 monitor.example.com:9090。</p>
        <label>启动命令<textarea readonly :value="command" /></label>
        <small v-if="token && commandToken !== token">请将 YOUR_TOKEN 替换为上方凭据，并按启动环境处理特殊字符。</small>
        <small>将 app.jar 换成业务 JAR，或将引号内的 -javaagent 参数加到已有命令的 -jar 或主类之前。</small>
        <p v-if="tls">已启用 TLS。使用私有 CA 时，在引号内追加 <code>;tls_ca=业务机上的证书路径</code>。</p>
        <div class="actions">
          <button class="outline" :disabled="!command" @click="copy('command')">
            <component :is="copied === 'command' ? Check : Copy" :size="15" />{{ copied === 'command' ? '已复制命令' : '复制启动命令' }}</button
          ><button class="primary" @click="close">完成</button>
        </div></template
      >
      <form v-else @submit.prevent="submit">
        <label v-if="modal === 'create'"
          >应用标识<input
            v-model="input"
            pattern="[a-z0-9][a-z0-9_\-]{0,62}"
            maxlength="63"
            placeholder="order-service"
            required
            autofocus
          /><small>使用小写字母、数字、下划线或连字符，首字符为字母或数字。</small></label
        >
        <p v-else-if="modal === 'rotate'">
          为 {{ target }} 生成新凭据后，旧凭据立即失效。请更新该应用的 Agent 配置。
        </p>
        <template v-else
          ><p>将永久删除 {{ target }} 及其监控数据。</p>
          <label>输入应用标识以确认<input v-model="input" required autocomplete="off" /></label
        ></template>
        <div class="actions">
          <button type="button" class="outline" :disabled="busy" @click="close">取消</button
          ><button
            :class="modal === 'delete' ? 'danger' : 'primary'"
            :disabled="busy || (modal === 'delete' && input !== target)"
          >
            {{
              busy ? '提交中…' : modal === 'delete' ? '确认删除' : modal === 'rotate' ? '确认轮换' : '创建'
            }}
          </button>
        </div>
      </form>
    </div>
  </NModal>
</template>
