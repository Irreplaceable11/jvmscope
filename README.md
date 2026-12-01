# JvmScope

JvmScope 支持随 JVM 启动加载和运行时 attach。两种入口使用同一份 Agent，采集 JVM 指标、Servlet 请求及请求内的 MySQL/PostgreSQL 调用，经 gRPC 写入每个应用独立的 SQLite 数据库。

## 构建与验证

在仓库根目录使用 JDK 25 和 Maven 3.9 构建。Agent 和共享协议以 Java 8 为编译目标。Maven 会安装项目指定的 Node.js，按锁文件构建 Vue 前端，并将静态资源打入 Spring Boot JAR。首次构建需要访问软件包仓库。

```sh
mvn clean verify
python tests/smoke.py
python tests/console_smoke.py
```

冒烟测试需要 Python 3。它启动两个真实 JVM，创建临时 SQLite 数据目录，检查 Agent 注册、周期性指标读回及上报凭据的权限，结束时关闭两个进程。可通过 `SMOKE_AGENT_JAVA` 指定被监控 JVM 的 java 可执行文件，服务端继续使用 PATH 上的 JDK 25。

## 启动服务端

PowerShell 示例。先把两个独立生成的随机凭据分别注入到 `JVMSCOPE_TOKEN` 和 `JVMSCOPE_ADMIN_TOKEN` 环境变量。

```powershell
$env:JVMSCOPE_APP = 'orders'
$env:JVMSCOPE_DATA_DIR = './data'
java --enable-native-access=ALL-UNNAMED -jar ./jvmscope-server/target/jvmscope-server-0.1.0-SNAPSHOT.jar
```

默认 gRPC 端口为 9090，HTTP 端口为 8080。服务端按上报 token 确定数据归属。当前快速启动示例使用本机明文连接。

每个应用有独立的有界写入队列和 `apps/<app>.db`。服务端在 SQLite 事务提交后确认批次。完整 JVM 样本以 Protobuf 保存。gRPC TLS、浏览器 HTTPS、数据保留期限和自适应采样见[运行配置](docs/operations.md)。

## 使用监控台

服务启动后打开 [本机监控台](http://localhost:8080/)，用 `JVMSCOPE_ADMIN_TOKEN` 登录。可只配置管理员凭据，随后在“应用管理”创建应用，将界面一次性显示的上报凭据提供给该应用的 Agent。轮换凭据会立即撤销旧凭据。删除应用会移除其监控数据。

选择应用后，可在同一时间范围查看 QPS、错误率、耗时分位数与 JVM 指标。从端点进入请求明细可查看参数和 SQL 时间线，从慢 SQL 排名可展开模板对应的执行样例。“采集配置”可调整采样、请求体、SQL 模式等选项，Agent 在后续成功上报时接收新版本。

应用目录与凭据摘要保存在数据目录的 `meta.db` 中。已有部署继续使用原应用库。启动配置 `JVMSCOPE_APP` / `JVMSCOPE_TOKEN` 及 `jvmscope.apps.<应用名>`（SHA-256 十六进制摘要）可导入初始应用。界面轮换后的凭据在重启后继续有效。显式更改已导入应用的配置凭据，会在下次启动时更新该应用的上报凭据。

脚本仍可使用管理员 Bearer 凭据调用 REST。浏览器登录使用 HttpOnly 会话 Cookie，写请求同时发送 `X-JvmScope-Request: 1`。查询支持 `GET /api/apps/{app}/overview` 和 `GET /api/apps/{app}/endpoints/trend?method=GET&route=...`，两者的 `from`、`to` 均为 Unix 毫秒。

## 接入一个 Java 应用

将 `jvmscope-agent/agent-dist/target/jvmscope-agent/` 整个目录复制到业务机器，保留其中的 `lib/`。在业务进程环境中设置相同的 `JVMSCOPE_TOKEN`，然后将 Agent 加到已有的 Java 启动命令中。

```powershell
java '-javaagent:./jvmscope-agent/jvmscope-agent.jar=server=127.0.0.1:9090;app=orders;instance=orders-1' -jar orders.jar
```

对于已经运行的应用，在目标机器用有权连接该 JVM 的账户运行发行包中的工具。将示例 PID 换成业务进程的 PID；目标 JVM 已设置 `JVMSCOPE_TOKEN` 时，可省略参数中的 token。

```powershell
java -jar ./jvmscope-agent/jvmscope-attach.jar 12345 'server=127.0.0.1:9090;app=orders;instance=orders-1'
```

用与目标 JVM 主版本一致的完整 JDK 运行工具，JDK 8 需保留其 `lib/tools.jar`。发行目录中保留 launcher 与 `lib/`。配置优先读取**目标进程**的环境变量。attach 成功后，从下一次进入 Servlet 的新请求开始采集，已打开的数据库连接和预编译语句可以继续使用。重复 attach 复用首次安装的实例。可通过应用配置的 `enabled` 开关暂停或恢复采集。

HotSpot JDK 21 可在目标 JVM 启动时显式指定 `-XX:+EnableDynamicAgentLoading`。若目标 JVM 禁止动态加载，工具会返回失败，下次启动应用时可使用 `-javaagent`。

首个上报窗口从增强就绪时开始，到一个上报周期结束时发送。若已加载的目标类增强失败，工具返回非零状态码；目标 JVM 日志中的 `[jvmscope]` 会标明插件、类加载器与失败原因。修正原因后可对同一 PID 重试。

使用管理员凭据读取实例列表和 JVM 采样点。

```powershell
$headers = @{ Authorization = "Bearer $env:JVMSCOPE_ADMIN_TOKEN" }
Invoke-RestMethod -Headers $headers http://localhost:8080/api/apps/orders/instances
Invoke-RestMethod -Headers $headers http://localhost:8080/api/apps/orders/instances/orders-1/jvm
```

## 请求与 SQL

每个同步 Servlet 请求都计入端点直方图。正常请求默认抽取 5% 的明细，异常、5xx 和达到慢阈值的请求优先于普通采样规则保留。每窗口最多 200 条请求明细，容量用尽后仍统计端点。SQL 偏移以请求开始时刻为原点，耗时使用毫秒。

```powershell
$app = 'http://localhost:8080/api/apps/orders'
Invoke-RestMethod -Headers $headers "$app/endpoints"
$requests = Invoke-RestMethod -Headers $headers "$app/requests?minMs=10&limit=20"
if ($requests.Count -gt 0) {
    $r = $requests[0]
    Invoke-RestMethod -Headers $headers "$app/requests/$($r.instanceId)/$($r.traceId)"
}
Invoke-RestMethod -Headers $headers "$app/sql/slow?top=10"
```

默认 SQL 模式为 `TEMPLATE`，请求体采集关闭。可按应用修改配置，Agent 在下次成功上报后应用。以下示例开启 `REAL`，准备语句的绑定值会进入监控数据库。MySQL 预编译批次使用模板，避免把最后一次绑定的参数记到整个批次上。普通 Statement 直接记录传入的 SQL 文本。

```powershell
Invoke-RestMethod -Method Put -Headers $headers -ContentType 'application/json' -Uri "$app/config" -Body '{"sqlMode":"REAL","requestSampleRate":0.1}'
```

`captureBody` 开启后缓存业务实际读取的文本或 JSON 等请求体，`maxBodyBytes` 默认 4096。Query、Form、Path 参数按 `maskedKeys` 屏蔽；SQL 和文本请求体按采集到的内容保存。SQL 关联范围为当前请求线程。开启 `captureOrphanSql` 后，后台线程中达到 `slowThresholdMs` 的 SQL 也计入慢 SQL 排名。排名基于已保存的记录。

## 验证真实请求和数据库

使用一个可连接的临时 MySQL 或 PostgreSQL 数据库，在环境变量中设置 `SMOKE_JDBC_URL`、`SMOKE_DB_USER` 和 `SMOKE_DB_PASSWORD`。以下命令构建示例 Spring Boot 应用，用发行包验证路由、请求体截断、参数脱敏、SQL 模式热切换，以及后台 SQL 采集。

```sh
mvn -f tests/sample-app/pom.xml package
python tests/request_sql_smoke.py
python tests/attach_smoke.py
```

兼容性与负载测试的版本、命令及实测结果见[验证记录](docs/validation.md)。
