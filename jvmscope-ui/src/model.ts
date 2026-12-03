export interface AppInfo {
  id: string
  instanceCount: number
  onlineCount: number
  createdAt: number
}
export interface Instance {
  instanceId: string
  host: string
  pid: number
  jvmVersion: string
  agentVersion: string
  startTime: number
  lastSeen: number
  online: boolean
}
export interface Stats {
  count: number
  errorCount: number
  clientErrorCount: number
  qps: number
  errorRate: number
  avgMs: number
  minMs: number
  maxMs: number
  p50: number
  p95: number
  p99: number
  buckets: number[]
}
export interface Point extends Stats {
  timestampMs: number
}
export interface Endpoint extends Stats {
  httpMethod: string
  route: string
}
export interface Overview {
  summary: Stats
  trend: Point[]
  topSlow: Endpoint[]
}
export interface RequestRow {
  instanceId: string
  traceId: string
  startTimeMs: number
  durationMs: number
  httpMethod: string
  uri: string
  route: string
  status: number
  sqlCount: number
}
export interface Sql {
  dbType: string
  dbTarget: string
  sql: string
  sqlTemplate: string
  offsetMs: number
  durationMs: number
  affectedRows: number
  batchSize: number
  error: string
}
export interface Detail extends RequestRow {
  methodTrace?: { calls: MethodCall[]; truncated: boolean } | null
  clientIp: string
  threadName: string
  queryParams: Record<string, string>
  formParams: Record<string, string>
  pathParams: Record<string, string>
  body: string
  bodyTruncated: boolean
  error: string
  sqls: Sql[]
  sqlOverflow: number
}
export interface MethodCall {
  parentId: number
  method: string
  descriptor: string
  offsetMs: number
  durationMs: number
  failed: boolean
  incomplete: boolean
}
export interface CallNode extends MethodCall {
  id: number
  children: CallNode[]
}
export interface SlowSql {
  dbType: string
  sqlTemplate: string
  count: number
  avgMs: number
  maxMs: number
}
export interface SqlSample {
  instanceId: string
  traceId: string | null
  timestampMs: number
  sql: string
  durationMs: number
  dbTarget: string
  error: string
}
export interface JvmPoint {
  timestampMs: number
  heapUsed: number
  heapCommitted: number
  heapMax: number
  nonHeapUsed: number
  nonHeapCommitted: number
  nonHeapMax: number
  threadsLive: number
  threadsBlocked: number
  threadsDeadlocked: number
  classesLoaded: number
  classesTotalLoaded: number
  classesUnloaded: number
  processCpu: number
  systemCpu: number
  openFds: number
  maxFds: number
  gcCountPerSec: number | null
  gcTimeMsPerSec: number | null
  pools: { name: string; type: string; used: number; committed: number; max: number }[]
  threads: {
    live: number
    daemon: number
    peak: number
    totalStarted: number
    runnable: number
    blocked: number
    waiting: number
    timedWaiting: number
    deadlocked: number
  }
}
export interface Config {
  traceMethods: boolean
  methodPackages: string[]
  version: number
  enabled: boolean
  reportIntervalSec: number
  requestSampleRate: number
  slowThresholdMs: number
  maxSqlLen: number
  maxSqlPerRequest: number
  maxBodyBytes: number
  maxEndpoints: number
  sqlMode: 'TEMPLATE' | 'REAL'
  captureBody: boolean
  captureOrphanSql: boolean
  maskedKeys: string[]
  excludePaths: string[]
}
