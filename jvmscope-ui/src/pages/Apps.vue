<script setup lang="ts">
import { computed, ref, onMounted } from 'vue'
import { NModal } from 'naive-ui'
import { ArrowUpRight, Box, Plus, KeyRound, Trash2, Copy, Check, Search } from 'lucide-vue-next'
import { api, appPath, message, useConsole } from '../shared'
const store = useConsole()
const filter = ref(''),
  modal = ref<'create' | 'rotate' | 'delete' | 'token' | null>(null),
  target = ref(''),
  input = ref(''),
  token = ref(''),
  error = ref(''),
  busy = ref(false),
  copied = ref(false)
const shown = computed(() =>
  store.apps.filter((a) => a.id.toLowerCase().includes(filter.value.trim().toLowerCase()))
)
onMounted(() =>
  store.loadApps().catch((e) => {
    error.value = message(e)
  })
)
function show(mode: 'create' | 'rotate' | 'delete', id = '') {
  modal.value = mode
  target.value = id
  input.value = ''
  error.value = ''
  copied.value = false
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
      token.value = res.data.token
      target.value = res.data.id
      modal.value = 'token'
    }
    await store.loadApps()
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}
async function copy() {
  try {
    await navigator.clipboard.writeText(token.value)
    copied.value = true
  } catch {
    error.value = '请选中下方凭据后手动复制。'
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
    <section class="modal" role="dialog" aria-modal="true" aria-labelledby="dialog-title">
      <h2 id="dialog-title">
        {{
          { create: '创建应用', rotate: '轮换上报凭据', delete: '删除应用', token: '上报凭据' }[
            modal || 'create'
          ]
        }}
      </h2>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <template v-if="modal === 'token'"
        ><p>{{ target }} 的凭据仅显示一次，请妥善保存。</p>
        <textarea readonly aria-label="上报凭据" :value="token" />
        <div class="actions">
          <button class="outline" @click="copy">
            <component :is="copied ? Check : Copy" :size="15" />{{ copied ? '已复制' : '复制凭据' }}</button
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
    </section>
  </NModal>
</template>
