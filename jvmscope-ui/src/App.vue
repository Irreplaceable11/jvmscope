<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  Activity,
  Boxes,
  ChartNoAxesCombined,
  ChevronRight,
  CircleUserRound,
  Clock3,
  Cpu,
  Database,
  Fingerprint,
  LayoutDashboard,
  LogOut,
  Menu,
  Network,
  RefreshCw,
  Settings2,
  SquareActivity,
  X,
} from 'lucide-vue-next'
import { api, appPath, message, timeQuery, useConsole } from './shared'
import type { Config } from './model'

const route = useRoute(),
  router = useRouter(),
  store = useConsole()
const username = ref(''),
  password = ref(''),
  error = ref(''),
  starting = ref(true),
  pending = ref(false),
  open = ref(false)
const auto = ref(true),
  custom = ref(false),
  from = ref(''),
  to = ref(''),
  rangeError = ref('')
const app = computed(() => String(route.params.app || ''))
const selection = computed(() => timeQuery(route.query))
const links = [
  { name: 'overview', label: '应用概览', icon: LayoutDashboard },
  { name: 'endpoints', label: '端点分析', icon: Network },
  { name: 'requests', label: '请求追踪', icon: ChartNoAxesCombined },
  { name: 'sql', label: '慢 SQL', icon: Database },
  { name: 'jvm', label: 'JVM 指标', icon: Cpu },
  { name: 'config', label: '采集配置', icon: Settings2 },
]
const mainName = computed(
  () => ({ endpoint: 'endpoints', detail: 'requests' })[String(route.name)] || route.name
)
const periodPage = computed(() =>
  ['overview', 'endpoints', 'endpoint', 'requests', 'sql', 'jvm'].includes(String(route.name))
)
let timer: ReturnType<typeof setInterval> | undefined
watch(
  [auto, periodPage, () => store.intervalSec, () => store.authenticated],
  () => {
    clearInterval(timer)
    if (auto.value && periodPage.value && store.authenticated)
      timer = setInterval(
        () => {
          if (document.visibilityState === 'visible') store.tick++
        },
        Math.max(1, store.intervalSec) * 1000
      )
  },
  { immediate: true }
)
watch([app, () => store.authenticated], ([id, logged], _, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  store.intervalSec = 10
  if (id && logged)
    api
      .get<Config>(appPath(id, '/config'), { signal: controller.signal })
      .then((r) => {
        if (!controller.signal.aborted) store.intervalSec = r.data.reportIntervalSec
      })
      .catch(() => {})
})
watch(
  () => route.fullPath,
  () => {
    open.value = false
    custom.value = false
  }
)
onBeforeUnmount(() => clearInterval(timer))
onMounted(async () => {
  try {
    await store.loadApps()
  } catch (e) {
    if ((e as { response?: { status: number } }).response?.status !== 401) error.value = message(e)
  } finally {
    starting.value = false
  }
})
async function login() {
  pending.value = true
  error.value = ''
  try {
    await api.post('/login', { username: username.value, password: password.value })
    password.value = ''
    await store.loadApps()
  } catch (e) {
    error.value = message(e)
  } finally {
    pending.value = false
  }
}
async function logout() {
  try {
    await api.post('/logout')
    store.signOut()
    await router.replace('/')
  } catch (e) {
    error.value = message(e)
  }
}
function setRange(event: Event) {
  const range = (event.target as HTMLSelectElement).value
  if (range === 'custom') {
    showCustom()
    return
  }
  custom.value = false
  router.replace({ query: { ...route.query, range, from: undefined, to: undefined, page: undefined } })
}
function localTime(value: number) {
  const d = new Date(value)
  return new Date(d.getTime() - d.getTimezoneOffset() * 60000).toISOString().slice(0, 16)
}
function showCustom() {
  rangeError.value = ''
  const now = Date.now()
  from.value = localTime(Number(selection.value.from) || now - 900000)
  to.value = localTime(Number(selection.value.to) || now)
  custom.value = true
}
function applyRange() {
  const start = new Date(from.value).getTime(),
    end = new Date(to.value).getTime()
  if (!Number.isFinite(start) || !Number.isFinite(end) || start < 0 || start >= end) {
    rangeError.value = '结束时间必须晚于开始时间。'
    return
  }
  custom.value = false
  router.replace({
    query: { ...route.query, range: 'custom', from: String(start), to: String(end), page: undefined },
  })
}
function switchApp(event: Event) {
  const id = (event.target as HTMLSelectElement).value
  if (id) router.push({ name: 'overview', params: { app: id }, query: selection.value })
}
</script>
<template>
  <main v-if="starting" class="splash"><Activity /> 正在连接监控服务…</main>
  <main v-else-if="!store.authenticated" class="login">
    <form class="login-card" @submit.prevent="login">
      <div class="brand">
        <span class="brand-icon"><Activity /></span><b>JvmScope</b>
      </div>
      <h1>管理员登录</h1>
      <label>管理员账号<input v-model="username" required autocomplete="username" autofocus /></label>
      <label
        >管理员密码<input
          v-model="password"
          type="password"
          required
          autocomplete="current-password"
      /></label>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <button class="primary" :disabled="pending">
        {{ pending ? '正在登录…' : '登录监控台' }} <ChevronRight :size="16" />
      </button>
    </form>
  </main>
  <div v-else class="shell">
    <button v-if="open" class="scrim" aria-label="关闭菜单" @click="open = false"></button>
    <aside :class="{ open }">
      <RouterLink class="brand" :to="{ name: 'apps' }"
        ><span class="brand-icon"><Activity /></span><b>JvmScope</b></RouterLink
      >
      <div class="side-inner">
        <label class="side-label" for="current-app">当前应用</label>
        <select id="current-app" :value="app" @change="switchApp">
          <option value="" disabled>选择应用</option>
          <option v-for="a in store.apps" :key="a.id" :value="a.id">{{ a.id }}</option>
        </select>
        <nav aria-label="主导航">
          <RouterLink :to="{ name: 'apps' }" :class="{ active: !app }"><Boxes />应用管理</RouterLink>
          <template v-if="app"
            ><div class="side-divider"></div>
            <RouterLink
              v-for="l in links"
              :key="l.name"
              :to="{ name: l.name, params: { app }, query: selection }"
              :class="{ active: mainName === l.name }"
              ><component :is="l.icon" />{{ l.label }}</RouterLink
            >
          </template>
        </nav>
      </div>
      <div class="account">
        <CircleUserRound /><span>管理员</span
        ><button aria-label="退出登录" title="退出登录" @click="logout"><LogOut :size="16" /></button>
      </div>
    </aside>
    <section class="workspace">
      <header class="topbar">
        <div class="crumb">
          <button class="mobile-menu icon-btn" aria-label="打开菜单" @click="open = true"><Menu /></button
          ><SquareActivity :size="16" /><RouterLink :to="{ name: 'apps' }">监控台</RouterLink
          ><template v-if="app"
            ><ChevronRight :size="14" /><strong>{{ app }}</strong></template
          >
        </div>
        <div v-if="periodPage" class="time-tools">
          <label class="range-select"
            ><Clock3 :size="15" /><select
              aria-label="时间范围"
              :value="custom ? 'custom' : selection.range"
              @change="setRange"
            >
              <option value="15m">最近 15 分钟</option>
              <option value="1h">最近 1 小时</option>
              <option value="24h">最近 24 小时</option>
              <option value="custom">自定义时间</option>
            </select></label
          >
          <button v-if="selection.range === 'custom'" class="link-btn" @click="showCustom">编辑</button>
          <button class="auto" :aria-pressed="auto" @click="auto = !auto">
            <i :class="{ 'live-dot': auto }"></i>{{ auto ? store.intervalSec + 's 刷新' : '暂停刷新' }}
          </button>
          <button class="icon-btn" aria-label="立即刷新" title="立即刷新" @click="store.tick++">
            <RefreshCw :size="16" />
          </button>
        </div>
      </header>
      <form v-if="custom" class="custom-range" @submit.prevent="applyRange">
        <label>开始时间<input v-model="from" type="datetime-local" required /></label
        ><label>结束时间<input v-model="to" type="datetime-local" required /></label
        ><button class="primary">应用范围</button
        ><button type="button" class="icon-btn" aria-label="取消自定义时间" @click="custom = false">
          <X :size="16" />
        </button>
        <p v-if="rangeError" class="error">{{ rangeError }}</p>
      </form>
      <div class="page">
        <p v-if="error" class="error" role="alert">
          {{ error }} <button class="link-btn" @click="error = ''">关闭</button>
        </p>
        <RouterView :key="app" />
      </div>
    </section>
  </div>
</template>
