import { expect, test, type Page } from '@playwright/test'

const id = 'orders'
const template = 'select name from orders where id = ?'
const now = Date.now()
const stats = {
  count: 7,
  errorCount: 1,
  clientErrorCount: 0,
  qps: 0.1,
  errorRate: 1 / 7,
  avgMs: 10,
  minMs: 1,
  maxMs: 41,
  p50: 9,
  p95: 40,
  p99: 41,
  buckets: [1, 1, 2, 2, 1, 0, 0, 0, 0, 0, 0, 0, 0],
}
const endpoint = { ...stats, httpMethod: 'GET', route: '/orders/{id}' }
const trace = {
  instanceId: 'orders-1',
  traceId: '18446744073709551610',
  startTimeMs: now - 5000,
  durationMs: 500,
  httpMethod: 'GET',
  uri: '/orders/7',
  route: endpoint.route,
  status: 200,
  sqlCount: 1,
}
const config = {
  version: 1,
  enabled: true,
  reportIntervalSec: 10,
  requestSampleRate: 0.05,
  slowThresholdMs: 200,
  maxSqlLen: 1024,
  maxSqlPerRequest: 100,
  maxBodyBytes: 4000,
  maxEndpoints: 1000,
  sqlMode: 'TEMPLATE',
  captureBody: false,
  captureOrphanSql: false,
  traceMethods: false,
  methodPackages: [] as string[],
  maskedKeys: ['password'],
  excludePaths: ['/health'],
}

async function fixture(page: Page, logged = true) {
  const apiErrors: string[] = [],
    pageErrors: string[] = []
  page.on('pageerror', (e) => pageErrors.push(e.message))
  let settings = { ...config }
  const setupTokens = new Map<string, string>()
  const apps = [{ id, onlineCount: 1, instanceCount: 1, createdAt: now }]
  await page.route('**/api/**', async (route) => {
    const req = route.request(),
      url = new URL(req.url()),
      path = decodeURIComponent(url.pathname),
      method = req.method()
    const json = (payload: unknown, status = 200) => route.fulfill({ status, json: payload })
    if (method !== 'GET' && req.headers()['x-jvmscope-request'] !== '1') return json({}, 403)
    if (path === '/api/login' && req.postDataJSON().username === 'operator' && req.postDataJSON().password === 'test-password') {
      logged = true
      return route.fulfill({ status: 204 })
    }
    if (!logged || path === '/api/login') return json({}, 401)
    if (path === '/api/logout') {
      logged = false
      return route.fulfill({ status: 204 })
    }
    if (path === '/api/apps') {
      if (method === 'GET') return json(apps)
      const { id } = req.postDataJSON()
      setupTokens.set(id, 'one-time-create')
      apps.push({ id, onlineCount: 0, instanceCount: 0, createdAt: now })
      return json({ id, token: 'one-time-create', grpcPort: 9443, tls: true }, 201)
    }
    const appId = path.split('/')[3]
    if (path.endsWith('/agent-setup')) return json({ id: appId, token: setupTokens.get(appId) ?? 'legacy-setup-token', grpcPort: 9443, tls: true })
    if (path.endsWith('/token/rotate')) {
      setupTokens.set(appId, 'one-time-rotate')
      return json({ id: appId, token: 'one-time-rotate', grpcPort: 9443, tls: true })
    }
    if (method === 'DELETE') {
      apps.splice(
        apps.findIndex((x) => x.id === path.split('/')[3]),
        1
      )
      return route.fulfill({ status: 204 })
    }
    const resource = path.slice(('/api/apps/' + id).length)
    switch (resource) {
      case '/config':
        if (method === 'PUT') settings = { ...settings, ...req.postDataJSON(), version: settings.version + 1 }
        return json(settings)
      case '/instances':
        return json([
          {
            instanceId: 'orders-1',
            host: 'localhost',
            pid: 23,
            jvmVersion: '21',
            lastSeen: now,
            online: true,
          },
        ])
      case '/overview':
        return json({ summary: stats, trend: [{ ...stats, timestampMs: now }], topSlow: [endpoint] })
      case '/endpoints':
        return json([endpoint])
      case '/endpoints/trend':
        return json([{ ...stats, timestampMs: now }])
      case '/requests':
        return json([trace])
      case '/requests/' + trace.instanceId + '/' + trace.traceId:
        return json({
          ...trace,
          pathParams: { id: '7' },
          methodTrace: { truncated: false, calls: [
            { parentId: 0, method: 'orders.Controller.get', descriptor: '()V', durationMs: 10 },
            { parentId: 1, method: 'orders.Service.find', descriptor: '(I)V', durationMs: 0.05 },
            { parentId: 1, method: 'orders.Service.find', descriptor: '(I)V', durationMs: 0.04 },
          ] },
          formParams: {},
          queryParams: {},
          body: '',
          error: '',
          sqls: [
            {
              sql: template,
              sqlTemplate: template,
              dbType: 'postgresql',
              dbTarget: 'orders',
              offsetMs: 12,
              durationMs: 91,
              affectedRows: -1,
            },
          ],
        })
      case '/sql/slow':
        return json([{ dbType: 'postgresql', sqlTemplate: template, count: 11, avgMs: 91, maxMs: 320 }])
      case '/sql/slow/samples':
        if (req.method() !== 'POST' || req.postDataJSON().sqlTemplate !== template) return json({}, 400)
        return json([
          {
            instanceId: trace.instanceId,
            traceId: trace.traceId,
            timestampMs: now,
            sql: template,
            durationMs: 91,
            dbTarget: 'orders',
            error: '',
          },
        ])
      case '/instances/orders-1/jvm':
        return json([
          {
            timestampMs: now,
            heapUsed: 1048576,
            heapCommitted: 2097152,
            nonHeapUsed: 4096,
            threadsLive: 14,
            processCpu: 0.12,
            systemCpu: 0.16,
            threadsBlocked: 0,
            classesLoaded: 77,
            openFds: -1,
            pools: [{ name: 'Eden', type: 'HEAP', used: 123, committed: 567, max: -1 }],
          },
        ])
      default:
        apiErrors.push(resource)
        return json({}, 404)
    }
  })
  return () => {
    expect(apiErrors).toEqual([])
    expect(pageErrors).toEqual([])
  }
}

test('管理员会话与应用凭据生命周期', async ({ page }) => {
  const check = await fixture(page, false)
  await page.goto('/')
  await page.getByLabel('管理员账号').fill('operator')
  await page.getByLabel('管理员密码').fill('test-password')
  await page.getByRole('button', { name: '登录监控台' }).click()
  await page.getByRole('button', { name: '创建应用' }).click()
  const appId = page.getByLabel('应用标识')
  await expect(appId).toBeFocused()
  await appId.click()
  await page.keyboard.type('new-app')
  await expect(appId).toHaveValue('new-app')
  await page.keyboard.press('Enter')
  await expect(page.getByRole('textbox', { name: '上报凭据' })).toHaveValue('one-time-create')
  await expect(page.getByRole('link', { name: '下载 Agent（ZIP）' })).toHaveAttribute('href', '/api/agent/download')
  await expect(page.getByLabel('gRPC 上报地址')).toHaveValue(/:9443$/)
  await page.getByLabel('gRPC 上报地址').fill('monitor.example:9443')
  await expect(page.getByLabel('启动命令', { exact: true })).toHaveValue(
    'java "-javaagent:./jvmscope-agent/jvmscope-agent.jar=server=monitor.example:9443;app=new-app;token=one-time-create;tls=true" -jar app.jar'
  )
  await page.getByLabel('gRPC 上报地址').fill('invalid;port')
  await expect(page.getByRole('button', { name: '复制启动命令' })).toBeDisabled()
  await page.getByRole('button', { name: '完成' }).click()
  const app = page.locator('article').filter({ hasText: 'new-app' })
  await page.reload()
  await app.getByRole('button', { name: '接入信息' }).click()
  await expect(page.getByLabel('上报凭据')).toHaveValue('one-time-create')
  await expect(page.getByLabel('启动命令', { exact: true })).toHaveValue(/token=one-time-create;tls=true/)
  await page.getByRole('button', { name: '完成' }).click()
  await page.locator('article').filter({ hasText: 'orders' }).getByRole('button', { name: '接入信息' }).click()
  await expect(page.getByLabel('上报凭据')).toHaveValue('legacy-setup-token')
  await expect(page.getByLabel('启动命令', { exact: true })).toHaveValue(/token=legacy-setup-token;/)
  await expect(page.getByRole('link', { name: '下载 Agent（ZIP）' })).toBeVisible()
  await page.getByRole('button', { name: '完成' }).click()
  await app.getByRole('button', { name: '轮换凭据' }).click()
  await page.getByRole('button', { name: '确认轮换' }).click()
  await expect(page.getByRole('textbox', { name: '上报凭据' })).toHaveValue('one-time-rotate')
  await expect(page.getByLabel('启动命令', { exact: true })).toHaveValue(/token=one-time-rotate;tls=true/)
  await page.getByRole('button', { name: '完成' }).click()
  await app.getByRole('button', { name: '删除 new-app' }).click()
  await expect(page.getByRole('button', { name: '确认删除' })).toBeDisabled()
  await page.getByLabel('输入应用标识以确认').fill('new-app')
  await page.getByRole('button', { name: '确认删除' }).click()
  await expect(app).toHaveCount(0)
  await page.getByRole('button', { name: '退出登录' }).click()
  await expect(page.getByRole('heading', { name: '管理员登录' })).toBeVisible()
  check()
})

test('概览、端点、请求和 SQL 样例可互相下钻', async ({ page }) => {
  const check = await fixture(page)
  await page.goto('/#/apps/orders?range=1h')
  await expect(page.getByRole('heading', { name: '请求趋势' })).toBeVisible()
  await page.getByRole('link', { name: 'GET /orders/{id}' }).click()
  await expect(page.getByRole('heading', { name: '耗时分布' })).toBeVisible()
  await page.getByRole('link', { name: 'GET /orders/7' }).click()
  await expect(page.getByText('Trace ' + trace.traceId)).toBeVisible()
  await expect(page.getByText('orders.Service.find').first()).toBeHidden()
  await page.getByText('orders.Controller.get').click()
  await expect(page.getByText('orders.Service.find')).toHaveCount(2)
  await expect(page.getByText('50 µs')).toBeVisible()
  await expect(page.getByRole('heading', { name: 'SQL 时间线' })).toBeVisible()
  await page.getByRole('link', { name: '请求追踪', exact: true }).first().click()
  await page.getByLabel('关键词').fill('orders')
  await page.getByLabel('最小耗时').fill('123')
  const query = page.waitForRequest(
    (r) => r.url().includes('/requests?') && new URL(r.url()).searchParams.get('minMs') === '123'
  )
  await page.getByRole('button', { name: '查询', exact: true }).click()
  await query
  await page.getByRole('link', { name: '慢 SQL', exact: true }).click()
  await page.getByRole('button', { name: new RegExp('select name') }).click()
  await page.getByRole('link', { name: '查看请求' }).click()
  await expect(page.getByRole('heading', { name: 'SQL 时间线' })).toBeVisible()
  await expect(page).toHaveURL(/range=1h/)
  check()
})

test('自定义时间、JVM 指标与配置热更新', async ({ page }) => {
  const check = await fixture(page)
  await page.goto('/#/apps/orders/jvm')
  await expect(page.getByRole('cell', { name: 'Eden' })).toBeVisible()
  await page.getByLabel('时间范围', { exact: true }).selectOption('custom')
  await page.getByLabel('开始时间').fill('2026-10-01T10:00')
  await page.getByLabel('结束时间').fill('2026-10-01T12:00')
  await page.getByRole('button', { name: '应用范围' }).click()
  await expect(page).toHaveURL(/range=custom/)
  await page.getByRole('link', { name: '采集配置' }).click()
  await page.getByLabel('SQL 模式').selectOption('REAL')
  await page.getByLabel('正常请求采样率').fill('0.2')
  await expect(page.getByLabel('采集业务方法调用')).not.toBeChecked()
  await page.getByLabel('采集业务方法调用').check()
  await page.getByLabel('业务包名').fill('com.example.orders')
  await page.getByRole('button', { name: '保存配置' }).click()
  await expect(page.getByRole('status')).toHaveText('已保存 · 版本 2')
  await page.reload()
  await expect(page.getByLabel('SQL 模式')).toHaveValue('REAL')
  await expect(page.getByLabel('采集业务方法调用')).toBeChecked()
  await expect(page.getByLabel('业务包名')).toHaveValue('com.example.orders')
  check()
})

test('移动布局与异步失败重试', async ({ page }) => {
  await fixture(page)
  await page.setViewportSize({ width: 390, height: 844 })
  await page.route('**/overview?**', (r) => r.fulfill({ status: 503, json: {} }), { times: 1 })
  await page.goto('/#/apps/orders')
  await expect(page.getByRole('alert')).toContainText('503')
  await page.getByRole('button', { name: '重试' }).click()
  await expect(page.getByRole('heading', { name: '请求趋势' })).toBeVisible()
  await page.getByRole('button', { name: '打开菜单' }).click()
  await page.getByRole('link', { name: '端点分析' }).click()
  await expect(page.getByRole('heading', { name: '端点分析' })).toBeVisible()
})
