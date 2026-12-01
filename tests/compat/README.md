# Servlet 与 JDBC 兼容测试

从仓库根目录构建 JvmScope，然后在有 PostgreSQL 可连接的机器上运行矩阵。服务端使用 PATH 上的 JDK 25。示例业务应用和 attach 工具共用 `COMPAT_JAVA` 指向的 Java 17 或 21，默认使用 PATH 上的 Java。程序只对测试库执行参数化查询，不创建表。

```sh
mvn verify
export SMOKE_JDBC_URL=jdbc:postgresql://127.0.0.1:5432/postgres
export SMOKE_DB_USER=postgres
# 在环境中提供 SMOKE_DB_PASSWORD。
python tests/compat/matrix.py
```

每个组合都会构建独立的 Spring Boot 可执行 JAR。脚本启动本地 JvmScope 服务端，给测试应用开启 100% 请求采样，并分别运行启动加载和 attach。attach 前会先通过 Servlet 在池中执行一次 SQL，再将 Agent 加载到同一 JVM。每种加载方式均交叉测试以下 12 条调用路径。

| 连接来源 | 数据访问方式 |
|---|---|
| HikariCP、Druid、DBCP2、DriverManager 直连 | JdbcTemplate、MyBatis 映射器、Hibernate Session |

每条路径均校验真实 HTTP 响应及持久化后的请求明细，包括路由模板、路径变量、状态码，以及恰好一条匹配的 PostgreSQL 执行记录。采集与数据库访问都走真实应用入口。

可按版本、容器或加载方式重跑。已有对应 JAR 时可以加 `--no-build`。

```sh
python tests/compat/matrix.py --boot 3.4.5 --container undertow --mode attach
```

## 2026-12-01 实测

在 Windows 上使用 Temurin 21.0.9 运行被监控应用和 attach 工具，Temurin 25.0.3 运行服务端，连接独立 PostgreSQL 16.6。以下八个组合均通过启动加载、运行时 attach 和全部十二条调用路径，共验证 192 个请求的路由与 SQL 关联。

| Spring Boot | 实际容器 | Hibernate | HikariCP | DBCP2 |
|---|---|---|---|---|
| 2.7.18 | Tomcat 9.0.83、Jetty 9.4.53.v20231009、Undertow 2.2.28.Final | 5.6.15.Final | 4.0.3 | 2.9.0 |
| 3.4.5 | Tomcat 10.1.40、Jetty 12.0.19、Undertow 2.3.18.Final | 6.6.13.Final | 5.1.0 | 2.12.0 |
| 4.0.6 | Tomcat 11.0.21、Jetty 12.1.8 | 7.2.12.Final | 7.0.2 | 2.13.0 |

Druid 固定为 1.2.27，MyBatis 为 3.5.19，pgjdbc 为 42.7.10，JdbcTemplate 使用各 Boot BOM 管理的版本。Boot 4.0.6 的矩阵覆盖该版本提供的 Tomcat 和 Jetty starter。该矩阵验证同线程 Servlet 请求和参数化查询。

## 定向端点查询测量

Windows 本机以 Python 自带的 SQLite 3.50.4 创建临时文件数据库，按 500 个间隔为 10 秒的窗口、100 个路由、4 个实例生成 200,000 行 `endpoint_stats`。查询时间范围覆盖全部 500 个窗口，选一个 GET 路由，使用服务端趋势 SQL 聚合 13 个直方图桶，输出 84 个一分钟时间桶。每种索引各预热一次，记录后续七次查询耗时的中位数。

| 索引 | SQLite 的索引查找条件 | 查询中位耗时 |
|---|---|---:|
| `(ts)` | 时间范围 | 31.1 ms |
| 增加 `(route,ts)` | 路由等值及时间范围 | 3.5 ms |

该测量只计本机 SQL 执行和读取结果，未计入 HTTP 往返。
