import { createApp } from 'vue'
import { createPinia } from 'pinia'
import { createRouter, createWebHashHistory } from 'vue-router'
import App from './App.vue'
import { api, useConsole } from './shared'
import './style.css'

const routes = [
  { path: '/', name: 'apps', component: () => import('./pages/Apps.vue') },
  { path: '/apps/:app', name: 'overview', component: () => import('./pages/Overview.vue') },
  { path: '/apps/:app/endpoints', name: 'endpoints', component: () => import('./pages/Endpoints.vue') },
  { path: '/apps/:app/endpoint', name: 'endpoint', component: () => import('./pages/Endpoint.vue') },
  { path: '/apps/:app/requests', name: 'requests', component: () => import('./pages/Requests.vue') },
  {
    path: '/apps/:app/requests/:instance/:trace',
    name: 'detail',
    component: () => import('./pages/Detail.vue'),
  },
  { path: '/apps/:app/sql', name: 'sql', component: () => import('./pages/Slow.vue') },
  { path: '/apps/:app/jvm', name: 'jvm', component: () => import('./pages/Jvm.vue') },
  { path: '/apps/:app/config', name: 'config', component: () => import('./pages/Config.vue') },
  { path: '/:pathMatch(.*)*', redirect: '/' },
]
const router = createRouter({ history: createWebHashHistory(), routes, scrollBehavior: () => ({ top: 0 }) })
const pinia = createPinia()
const store = useConsole(pinia)
api.interceptors.response.use(
  (r) => r,
  (error) => {
    if (error.response?.status === 401) store.signOut()
    return Promise.reject(error)
  }
)
createApp(App).use(pinia).use(router).mount('#app')
