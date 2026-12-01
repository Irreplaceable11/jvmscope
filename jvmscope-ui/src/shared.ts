import axios from 'axios'
import { defineStore } from 'pinia'
import { computed, ref, shallowRef, watch } from 'vue'
import { useRoute, type LocationQuery } from 'vue-router'
import type { AppInfo } from './model'

export const api = axios.create({ baseURL: '/api', timeout: 20000 })
api.interceptors.request.use((request) => {
  if (request.method !== 'get') request.headers.set('X-JvmScope-Request', '1')
  return request
})
export const useConsole = defineStore('console', () => {
  const apps = ref<AppInfo[]>([])
  const authenticated = ref(false)
  const tick = ref(0)
  const intervalSec = ref(10)
  async function loadApps() {
    const { data } = await api.get<AppInfo[]>('/apps')
    apps.value = data
    authenticated.value = true
  }
  function signOut() {
    authenticated.value = false
    apps.value = []
    intervalSec.value = 10
  }
  return { apps, authenticated, loadApps, signOut, tick, intervalSec }
})
export function message(error: unknown) {
  if (!axios.isAxiosError(error)) return '操作失败，请重试。'
  const status = error.response?.status
  if (status === 401) return '管理员凭据无效或会话已过期，请重新登录。'
  if (status === 403) return '当前会话没有操作权限。'
  if (status === 404) return '找不到这条记录，可能已超过保留期限。'
  if (status === 409) return '数据已发生变化或名称已存在，请刷新后重试。'
  if (status === 400) return '请求参数无效，请检查输入。'
  if (status === 429) return '操作过于频繁，请稍后重试。'
  return status ? '服务暂时无法完成操作（HTTP ' + status + '）。' : '无法连接服务端，请检查连接后重试。'
}
export const ranges: Record<string, number> = { '15m': 900000, '1h': 3600000, '24h': 86400000 }
export function timeQuery(q: LocationQuery) {
  if (q.range === 'custom' && typeof q.from === 'string' && typeof q.to === 'string') {
    const from = Number(q.from),
      to = Number(q.to)
    if (
      Number.isSafeInteger(from) &&
      Number.isSafeInteger(to) &&
      from >= 0 &&
      from < to &&
      to <= 8640000000000000
    )
      return { range: 'custom', from: q.from, to: q.to }
  }
  return { range: typeof q.range === 'string' && Object.hasOwn(ranges, q.range) ? q.range : '15m' }
}
export function windowParams(q: LocationQuery) {
  const selection = timeQuery(q)
  if (selection.range === 'custom') return { from: Number(selection.from), to: Number(selection.to) }
  const to = Date.now()
  return { from: to - ranges[selection.range], to }
}
export const appPath = (id: string, path: string) => '/apps/' + encodeURIComponent(id) + path
export const num = (n: number | null | undefined, digits = 1) =>
  n == null || !Number.isFinite(n) || n < 0
    ? '—'
    : n.toLocaleString('zh-CN', { maximumFractionDigits: digits })
export const date = (n: number) =>
  Number.isFinite(n) && n > 0 ? new Date(n).toLocaleString('zh-CN', { hour12: false }) : '—'
export const ms = (n: number) => num(n, 2) + ' ms'
export const percent = (n: number) => num(n * 100, 2) + '%'
export const mib = (n: number) => (n >= 0 && Number.isFinite(n) ? n / 1048576 : null)
export const valueOf = (q: unknown) => (typeof q === 'string' ? q : '')

// A route change replaces the current query. Polling waits for slow queries to finish.
export function useLoad<T>(load: (signal: AbortSignal) => Promise<T>, refresh = true) {
  const route = useRoute(),
    store = useConsole()
  const data = shallowRef<T>()
  const busy = ref(true),
    error = ref(''),
    reloadKey = ref(0)
  watch(
    [() => route.fullPath, reloadKey],
    async (keys, previous, onCleanup) => {
      const controller = new AbortController()
      onCleanup(() => controller.abort())
      if (keys[0] !== previous?.[0]) data.value = undefined
      busy.value = true
      error.value = ''
      try {
        const result = await load(controller.signal)
        if (!controller.signal.aborted) data.value = result
      } catch (e) {
        if (!controller.signal.aborted) error.value = message(e)
      } finally {
        if (!controller.signal.aborted) busy.value = false
      }
    },
    { immediate: true }
  )
  if (refresh) watch(() => store.tick, () => { if (!busy.value) reloadKey.value++ })
  return { data, busy, error, reload: () => reloadKey.value++ }
}
export function useApp() {
  const route = useRoute()
  const app = computed(() => String(route.params.app ?? ''))
  function get<T>(path: string, signal: AbortSignal, params = {}) {
    return api.get<T>(appPath(app.value, path), { signal, params }).then((r) => r.data)
  }
  return { app, route, get }
}
