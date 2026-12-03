# M5–M7 验证记录

下列结果来自 Windows 11 x64 本机。服务端运行在 Temurin 25.0.3，数据库、监听端口和凭据均为测试临时创建。构建入口是仓库根目录的 `mvn clean verify`。

## 控制台与数据通路

| 检查 | 覆盖范围 |
|---|---|
| JAR 与管理 API | `python tests/console_smoke.py` 检查 JAR 内 HTML、JS、CSS、管理员会话、应用新建与轮换、配置持久化、退出和删除 |
| 浏览器 | 在 `jvmscope-ui` 运行 `npm ci`、`npm run build`、`npx playwright install chromium`、`npm test`。4 组交互测试用固定数据覆盖九个页面。另在真实 JAR 上以 Chrome 完成登录、创建应用、配置保存、刷新读回和退出，并对真实 PostgreSQL 请求验证概览计数、请求 SQL 时间线及五条慢 SQL 执行样例 |
| Agent 加载 | JDK 8u291、11.0.23、17.0.9、21.0.9、25.0.3 各自通过启动加载及运行时 attach，两种入口均完成注册、连续上报、鉴权隔离及 SQLite 读回 |
| TLS | JDK 8u291、11.0.23、17.0.14、21.0.9、25.0.3 通过启动加载，JDK 25 另通过 attach。分别验证受信任证书成功、主机名不匹配和不信任 CA 拒绝连接 |
| 驱动 | MySQL 8.4.4 实库分别搭配 Connector/J 5.1.49、8.0.30、8.4.0，PostgreSQL 16.6 搭配 pgjdbc 42.2.29、42.3.10、42.4.5、42.5.6、42.6.2、42.7.7。普通语句、预编译参数、批处理及 Advice 命中断言全部通过 |
| 运行中 attach | 在 MySQL 及 PostgreSQL 上分别执行 `tests/request_sql_smoke.py` 和 `tests/attach_smoke.py`。覆盖旧物理连接与旧语句复用、切换中的请求及 SQL、驱动延迟加载、重复 attach、SQL 模式热切换及后台 SQL |

指定 `SMOKE_AGENT_JAVA`、`SMOKE_ATTACH_JAVA` 后，可用 `python tests/smoke.py` 和 `python tests/smoke.py --attach` 复测特定 JDK。真实驱动单测使用 `JVMSCOPE_TEST_JDBC_DRIVER`（目标驱动 JAR 绝对路径）、`JVMSCOPE_TEST_JDBC_URL`、`JVMSCOPE_TEST_JDBC_USER`、`JVMSCOPE_TEST_JDBC_PASSWORD`。设置后运行：

```sh
mvn -pl jvmscope-agent/plugins/plugin-jdbc -am test -Dtest=JdbcPluginTest -Dsurefire.failIfNoSpecifiedTests=false
```

Spring Boot、Servlet 容器、连接池及数据访问框架的组合与复测方法见[框架兼容测试](../tests/compat/README.md)。

## M7 请求上下文

- 在 Temurin 21.0.9 上开启 Spring Boot 虚拟线程，使用 PostgreSQL 16.6 实库。分别执行 `python tests/request_sql_smoke.py --virtual` 和 `python tests/request_sql_smoke.py --virtual --attach`。两种加载方式均检查异步回调的 SQL，以及并发请求复用同一工作线程时每条 SQL 的实际参数和所属请求。
- `RequestCollectorTest` 用屏障让同一请求的两个 JDBC 调用同时在途，覆盖并发收集和条数上限。另覆盖跨过请求结束点的 SQL，以及迟到任务在另一请求线程上抛错后恢复原绑定。
- 本机另做了独立的对象滞留检查。JDK 21 的采集器在 64 MiB 堆内依次结束 8,000 个请求，每个请求带 64 KiB 模拟负载，派出的虚拟线程任务均等待同一个闸门。全部请求结束、8,000 个任务均到达闸门后放行，每个任务都验证了旧请求已失效。这项检查测的是已结束请求的引用释放，生产流量下同时在途请求的容量仍需按实际负载测量。

## HTTP 负载

先执行 `mvn -f tests/sample-app/pom.xml package`，再执行 `python tests/load_smoke.py`。脚本在本机回环地址用 8 条持久 HTTP 连接请求真实 Servlet，每个模式使用新的业务 JVM，预热 4,000 次后测 12,000 次，轮换顺序共三轮。开启采集时逐轮核对上报端点计数（含预热）。下表取三轮各指标的中位数。

| 业务 JVM 模式 | 吞吐（请求/s） | 客户端 P50（ms） | 客户端 P95（ms） |
|---|---:|---:|---:|
| 无 Agent | 4,871 | 1.349 | 3.591 |
| Agent 开启采集 | 6,042 | 1.148 | 2.731 |
| Agent 加载，采集关闭 | 5,593 | 1.238 | 2.935 |

这次测试与其他验证共享 16 个逻辑处理器，无 Agent 的单轮吞吐在 4,535 至 6,364 请求/s 之间。结果确认并发下请求成功且端点计数完整，环境波动大于部分模式差异，不能据此量化 Agent 的微秒级开销。服务端双应用并发写入、队列背压与恢复见[运行配置和压力检查](operations.md)。
