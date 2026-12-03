<!-- understanding-layer:v2 {"id": "request-method-tracing", "name": "按业务包采样的请求方法调用树", "language": "zh", "files": {"README.md": "0150c7f1c6d73c689326d44f602334b48f19719a90fb699dc523e506d5bbdf0f", "jvmscope-agent/agent-bootstrap/src/main/java/io/jvmscope/bootstrap/Spy.java": "357ca42c64ce5dc9799b7cdd84c96e5974c3f71705cc949de6549b980f6dbae2", "jvmscope-agent/agent-core/src/main/java/io/jvmscope/core/Bootstrap.java": "350bdcb6dbf6adb029ce4e17a2e62c0c7773feddc1cdb5c23f1626815589340f", "jvmscope-agent/agent-core/src/main/java/io/jvmscope/core/BusinessMethods.java": "6e3f1d62698f89d89c2657f8d06602af699dfb6ae827b50375df008b7d111421", "jvmscope-agent/agent-core/src/main/java/io/jvmscope/core/MethodCalls.java": "8ae04644969f383e07443c49339d16ddefbcc0fe491512f7d53a3ebf0bac6435", "jvmscope-agent/agent-core/src/main/java/io/jvmscope/core/RequestCollector.java": "2f6aa3d61de2cc5ec31fe5b07ff0eea0b04e375ca7a6980c6e814f6ed299db1b", "jvmscope-agent/agent-core/src/main/java/io/jvmscope/core/TaskBinding.java": "d88462f129f1ccdacd944e793af2d485f9eeaeec33f479824f50789d641bee96", "jvmscope-agent/agent-core/src/test/java/io/jvmscope/core/RequestCollectorTest.java": "57e4eb526a9b599b908fc8c508926905f63e669dc4b63b68deb6cb7f09330ae4", "jvmscope-proto/src/main/proto/jvmscope/v1/agent.proto": "d09ec5723780e5ff6ccb946dcd1290fdd93874bb735da0d38f630eae5f9bff95", "jvmscope-server/src/main/java/io/jvmscope/server/AppConfig.java": "fda052a531ed82c304f8fa25f78a351e3ec83a44369a2b50958c675412dee9fb", "jvmscope-server/src/main/java/io/jvmscope/server/TraceQuery.java": "a374dac6d7c2b9a2e372fa9238720954375145218abf5b6f7858dbd0d9141415", "jvmscope-server/src/main/java/io/jvmscope/server/TraceStorage.java": "4f5de834fcd64c25d237b6c576bd4e2e9461ec85130b19ab0ea82d38bcee28eb", "jvmscope-server/src/test/java/io/jvmscope/server/QueryTest.java": "addb6b4577038f44261d39d0165cbb6fed16d3c734a6be63d6727983b9dd6301", "jvmscope-ui/src/components/MethodBranch.vue": "548163a1803ce38f9e680e626ad43515a355eb7845a9cd4f44b1c5071c4621e8", "jvmscope-ui/src/model.ts": "6f5e34bed85e5cb1a3809c84972a81973547b6ae2d67b9a71870138ea7b42cb5", "jvmscope-ui/src/pages/Config.vue": "a494eccb21d880227d580fa1751b617b9a31a70368bf2a4230f772da11138a08", "jvmscope-ui/src/pages/Detail.vue": "e540df376cf412c17faec532e9640e1970b11b2869eff1fe37256c795e059b20", "jvmscope-ui/tests/console.spec.ts": "b9a65c87f57f419e496bc0568d5c74ed2662520ca7676823f81cf8395520d932", "tests/load_smoke.py": "cd4f65b859947eb0d014d42bf0945aa401094648d69e02b5121ff33abee886de", "tests/method_trace_smoke.py": "09eb79743a8b6cf8f52b0f4b90a04102458c72dcbec75424b59c4f6b24cac2f5", "tests/sample-app/src/main/java/io/jvmscope/test/methods/MethodFixture.java": "dfc87579ad005c461d0d702a2123e9349860581799f4afd16d4f369764fa6760", "jvmscope-agent/agent-core/src/main/java/io/jvmscope/core/FieldAccessors.java": "716c806b2fdc37bd77b7f931e00eb5af4843ee5f1cd05bfbd20f0f3c88d3e07d"}, "aliases": ["业务方法", "业务包名", "方法耗时", "调用树"], "issues": [], "assumptions": [{"text": "现场业务包范围和每请求的方法调用次数需要用实际流量衡量。", "risk": "极高频短方法或更高采样率可能增加 CPU、上报量和尾延迟。", "status": "open"}]} -->
# 按业务包采样的请求方法调用树

## 验收条件

<!-- understanding-layer:goal -->
在采集配置填写业务包，默认关闭。对入口采样命中的请求逐次展示业务方法及耗时。直接访问字段的 JavaBean 方法自动跳过，额度留给业务调用。
<!-- understanding-layer:end-goal -->

## 当前行为

应用可独立保存开关和多个 Java 包名，匹配包及其子包。新版 Agent 收到配置后增强匹配方法，调整范围或关闭会重新处理已加载类。请求沿用正常请求采样率和自适应降采样。详情树逐次记录父调用、方法名、签名和包含子调用的耗时，标识异常退出和截至请求结束时仍在执行的调用。支持已有的任务上下文传播。每个请求保留前 256 次调用，发生截断时页面提示。历史记录、旧版 Agent 或未命中入口采样的请求可以只有原有的 HTTP 与 SQL 明细。 Agent 在插桩时跳过只读写字段的 getX、isX、setX，以及赋值后返回 this 的链式 setter。分页、计算、校验、同步和其他含业务逻辑的方法继续计时。该过滤作用于新版 Agent 采集的新请求。

## 未决风险

- **[未决]** 现场业务包范围和每请求的方法调用次数需要用实际流量衡量。 — 极高频短方法或更高采样率可能增加 CPU、上报量和尾延迟。

## 变更历史

<!-- understanding-layer:history -->
<a id="change-skip-simple-accessors"></a>
<!-- understanding-layer:change skip-simple-accessors 0622d51a1ac722862b8bc43f17ab668cf82f3610a1b5c88c96993bbf858807f4 -->
### 2026-12-03 · 跳过单纯读写字段的 getter 和 setter

列表转 DTO 时反复访问字段会耗尽每请求 256 次调用的名额，后续业务判断可能被截断。

**代码版本** git 771ee76+dirty files sha256:3b64a433da22

**当时的验收条件**

在采集配置填写业务包，默认关闭。对入口采样命中的请求逐次展示业务方法及耗时。直接访问字段的 JavaBean 方法自动跳过，额度留给业务调用。

**变更后的行为**

应用可独立保存开关和多个 Java 包名，匹配包及其子包。新版 Agent 收到配置后增强匹配方法，调整范围或关闭会重新处理已加载类。请求沿用正常请求采样率和自适应降采样。详情树逐次记录父调用、方法名、签名和包含子调用的耗时，标识异常退出和截至请求结束时仍在执行的调用。支持已有的任务上下文传播。每个请求保留前 256 次调用，发生截断时页面提示。历史记录、旧版 Agent 或未命中入口采样的请求可以只有原有的 HTTP 与 SQL 明细。 Agent 在插桩时跳过只读写字段的 getX、isX、setX，以及赋值后返回 this 的链式 setter。分页、计算、校验、同步和其他含业务逻辑的方法继续计时。该过滤作用于新版 Agent 采集的新请求。

**行为变化**

| 场景 | 之前 | 现在 | 证据状态 |
| --- | --- | --- | --- |
| 请求循环执行 300 轮 DTO 字段访问 | 旧发行包的实测树包含反复出现的 getCount、setCount、setCanDelete 和 isCanDelete，业务树断言失败。 | 上述字段访问不再占名额，树中保留入口、分页、校验 setter、权限判断和带计算的零参数 getter 共五次调用，无截断。 | 已验证 |

**验证依据**

- **已验证 · 发行包跳过字段访问器并保留业务方法** 启动加载及运行时 attach 均通过。每轮 4 次访问器调用，连续 300 轮后仍能读取完整业务调用树。控制台下载的 ZIP 与该发行包 SHA-256 一致。
  - run `9beda1f27b74`
  - **验证方式** mvn -B -ntp -Dskip.npm=true verify && mvn -q -f tests/sample-app/pom.xml package && python tests/method_trace_smoke.py && python tests/method_trace_smoke.py --attach && python tests/console_smoke.py
  - **验证版本** git 771ee76+dirty files sha256:3b64a433da22
  - 输出摘录

        WARNING: A terminally deprecated method in sun.misc.Unsafe has been called
        WARNING: sun.misc.Unsafe::staticFieldBase has been called by com.google.inject.internal.aop.HiddenClassDefiner (file:/D:/MAVEN/apache-maven-3.9.11/lib/guice-5.1.0-classes.jar)
        WARNING: Please consider reporting this to the maintainers of class com.google.inject.internal.aop.HiddenClassDefiner
        WARNING: sun.misc.Unsafe::staticFieldBase will be removed in a future release
        [INFO] Scanning for projects...
        [INFO] ------------------------------------------------------------------------
        [INFO] Detecting the operating system and CPU architecture
        [INFO] ------------------------------------------------------------------------
        [INFO] os.detected.name: windows
        [INFO] os.detected.arch: x86_64
        [INFO] os.detected.bitness: 64
        [INFO] os.detected.version: 10.0
        [INFO] os.detected.version.major: 10
        [INFO] os.detected.version.minor: 0
        [INFO] os.detected.classifier: windows-x86_64
        [INFO] -----------------------------------------------
        [… 省略 31517 字符 …]
        se has been called by com.google.inject.internal.aop.HiddenClassDefiner (file:/D:/MAVEN/apache-maven-3.9.11/lib/guice-5.1.0-classes.jar)
        WARNING: Please consider reporting this to the maintainers of class com.google.inject.internal.aop.HiddenClassDefiner
        WARNING: sun.misc.Unsafe::staticFieldBase will be removed in a future release
        PASS: packaged method tracing, premain, default off, hot packages, repeats, exceptions, async parent, 256-call cap and head sampling; 300 iterations of 4 accessors, 5 business calls retained without truncation
        JvmScope is installed in JVM 6764
        PASS: packaged method tracing, attach, default off, hot packages, repeats, exceptions, async parent, 256-call cap and head sampling; 300 iterations of 4 accessors, 5 business calls retained without truncation
        PASS: downloaded Agent matches distribution SHA-256 b40fffee34fa2982e5131ded4b7cf8c5cfc39743d87370ac84ff1e0d84fd48c3
        PASS: packaged SPA, session login/logout, write protection, application CRUD, config persistence


**实现与取舍**

只在类增强时检查方法签名和实际字节码。符合纯字段访问模式的方法不插入计时探针。构建期间前端进程占用 esbuild，使用同一锁文件独立安装依赖并完成前端构建，随后 Maven 复用该产物完成验证。

<a id="change-sample-business-methods"></a>
<!-- understanding-layer:change sample-business-methods d07b27d251f7aefe22f0d075b571e0c932ed9362a67fa3d8d7e96b663f367a0c -->
### 2026-12-03 · 在请求详情展开业务方法并查看每次调用耗时

用现有 Byte Buddy 方法探针和请求上下文，把接口耗时定位到实际调用的业务方法。按包选择、请求入口采样和每请求上限控制采集成本。

**代码版本** git 771ee76+dirty files sha256:1777a1ae8356

**当时的验收条件**

在采集配置填写业务包，默认关闭。开启后，仅对入口采样命中的请求记录业务方法，详情可展开调用关系并查看每次调用耗时。

**变更后的行为**

应用可独立保存开关和多个 Java 包名，匹配包及其子包。新版 Agent 收到配置后增强匹配方法，调整范围或关闭会重新处理已加载类。请求沿用正常请求采样率和自适应降采样。详情树逐次记录父调用、方法名、签名和包含子调用的耗时，标识异常退出和截至请求结束时仍在执行的调用。支持已有的任务上下文传播。每个请求保留前 256 次调用，发生截断时页面提示。历史记录、旧版 Agent 或未命中入口采样的请求可以只有原有的 HTTP 与 SQL 明细。

**行为变化**

| 场景 | 之前 | 现在 | 证据状态 |
| --- | --- | --- | --- |
| 配置业务包后查看已采样请求 | 原协议和请求页仅包含请求与 SQL 明细。 | 请求详情可展开 Controller、实际 Service 实现、私有方法和异步子调用，同一方法多次执行分别展示耗时。 | 已验证 |
| 默认、关闭或采样率为零 | 没有业务方法配置项。 | 默认关闭。已开启但未命中入口采样时，慢请求仍可保留原明细，方法树为空缺。 | 已验证 |

**假设与风险**

- **[未决]** 现场业务包范围和每请求的方法调用次数需要用实际流量衡量。 — 极高频短方法或更高采样率可能增加 CPU、上报量和尾延迟。

**验证依据**

- **已验证 · 全模块构建、异步边界和历史记录兼容** 全模块 Maven verify 成功。验证请求结束时仍运行的方法、迟到任务的隔离、旧请求解码，以及拒绝非法父节点和非有限耗时。
  - run `40051bc868bb`
  - **验证方式** mvn -B -ntp verify
  - **验证版本** git 771ee76+dirty files sha256:11553a55e49b
  - 输出摘录

        WARNING: A terminally deprecated method in sun.misc.Unsafe has been called
        WARNING: sun.misc.Unsafe::staticFieldBase has been called by com.google.inject.internal.aop.HiddenClassDefiner (file:/D:/MAVEN/apache-maven-3.9.11/lib/guice-5.1.0-classes.jar)
        WARNING: Please consider reporting this to the maintainers of class com.google.inject.internal.aop.HiddenClassDefiner
        WARNING: sun.misc.Unsafe::staticFieldBase will be removed in a future release
        [INFO] Scanning for projects...
        [INFO] ------------------------------------------------------------------------
        [INFO] Detecting the operating system and CPU architecture
        [INFO] ------------------------------------------------------------------------
        [INFO] os.detected.name: windows
        [INFO] os.detected.arch: x86_64
        [INFO] os.detected.bitness: 64
        [INFO] os.detected.version: 10.0
        [INFO] os.detected.version.major: 10
        [INFO] os.detected.version.minor: 0
        [INFO] os.detected.classifier: windows-x86_64
        [INFO] -----------------------------------------------
        [… 省略 33665 字符 …]
        .. SUCCESS [  0.179 s]
        [INFO] agent-report ....................................... SUCCESS [  6.327 s]
        [INFO] agent-core ......................................... SUCCESS [  2.510 s]
        [INFO] plugin-servlet ..................................... SUCCESS [  1.303 s]
        [INFO] plugin-jdbc ........................................ SUCCESS [  0.832 s]
        [INFO] plugin-executor .................................... SUCCESS [  0.241 s]
        [INFO] agent-bundle ....................................... SUCCESS [  8.852 s]
        [INFO] agent-dist ......................................... SUCCESS [  1.801 s]
        [INFO] jvmscope-server .................................... SUCCESS [ 41.627 s]
        [INFO] ------------------------------------------------------------------------
        [INFO] BUILD SUCCESS
        [INFO] ------------------------------------------------------------------------
        [INFO] Total time:  01:08 min
        [INFO] Finished at: 2026-12-03T14:15:33+08:00
        [INFO] ------------------------------------------------------------------------

- **已验证 · 运行中挂载后配置已加载的业务类** 在已运行的 Servlet 应用上 attach。默认关闭后热开启、切换包名、关闭采样再恢复均通过。对实际 Service 实现、两次私有调用、异常退出、异步父节点和截断进行了断言。
  - run `08b02584608b`
  - **验证方式** python tests/method_trace_smoke.py --attach
  - **验证版本** git 771ee76+dirty files sha256:b9743d7a5dda
  - 输出摘录

        JvmScope is installed in JVM 25648
        PASS: packaged method tracing, attach, default off, hot packages, repeats, exceptions, async parent, 256-call cap and head sampling

- **已验证 · 浏览器配置与逐次调用展开** 本机 Chrome 四组 Playwright 用例通过。配置保存后刷新读回，同一方法的两次调用可在父节点下展开并查看各自耗时。
  - run `d751bef2c097`
  - **验证方式** cd jvmscope-ui && npm test
  - **验证版本** git 771ee76+dirty files sha256:6d547d0990f9
  - 输出摘录


        > jvmscope-ui@0.1.0 test
        > playwright test


        Running 4 tests using 1 worker

        (node:30000) Warning: The 'NO_COLOR' env is ignored due to the 'FORCE_COLOR' env being set.
        (Use `node --trace-warnings ...` to show where the warning was created)
          ok 1 tests\console.spec.ts:185:1 › 管理员会话与应用凭据生命周期 (4.1s)
          ok 2 tests\console.spec.ts:234:1 › 概览、端点、请求和 SQL 样例可互相下钻 (828ms)
          ok 3 tests\console.spec.ts:263:1 › 自定义时间、JVM 指标与配置热更新 (712ms)
          ok 4 tests\console.spec.ts:287:1 › 移动布局与异步失败重试 (626ms)

          4 passed (8.3s)

- **已验证 · 发行包 5% 采样本机 HTTP 负载对照** 真实 Spring Boot 应用，JDK 25，8 条并发连接，每个采样请求 24 次方法调用，固定 5% 采样。每个模式预热 4,000 次后测 12,000 次，交替顺序各三轮。关闭与开启时的中位吞吐分别为 7,603 和 7,572 请求/秒，P95 分别为 2.078 和 2.103 ms。测试包含配置热切换、异常、异步父节点、重复调用和 256 次上限。
  - run `1d03f212a1f1`
  - **验证方式** python tests/method_trace_smoke.py --load
  - **验证版本** git 771ee76+dirty files sha256:9a385ae0f1a9
  - 输出摘录

        method tracing False: {'rps': 6242.8, 'p50_ms': 1.109, 'p95_ms': 2.636, 'p99_ms': 3.814}
        method tracing True: {'rps': 7319.4, 'p50_ms': 0.952, 'p95_ms': 2.176, 'p99_ms': 3.133}
        method tracing True: {'rps': 7571.7, 'p50_ms': 0.924, 'p95_ms': 2.103, 'p99_ms': 2.909}
        method tracing False: {'rps': 7603.3, 'p50_ms': 0.924, 'p95_ms': 2.061, 'p99_ms': 2.936}
        method tracing False: {'rps': 7677.8, 'p50_ms': 0.909, 'p95_ms': 2.078, 'p99_ms': 2.859}
        method tracing True: {'rps': 7781.3, 'p50_ms': 0.895, 'p95_ms': 2.016, 'p99_ms': 2.871}
        median (False): {'rps': 7603.3, 'p50_ms': 0.924, 'p95_ms': 2.078, 'p99_ms': 2.936}
        median (True): {'rps': 7571.7, 'p50_ms': 0.924, 'p95_ms': 2.103, 'p99_ms': 2.909}
        PASS: packaged method tracing, premain, default off, hot packages, repeats, exceptions, async parent, 256-call cap and head sampling


**实现与取舍**

耗时使用单调时钟。父节点是最近一层已采集的调用，并行区间可能重叠。方法参数和返回值不进入方法记录。异步任务传递父节点编号并共享请求的弱引用，请求结束后释放关联。调用树作为可选 Protobuf 字段随原请求持久化，沿用原有批次字节预算和保留期。
