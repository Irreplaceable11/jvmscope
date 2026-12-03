<!-- understanding-layer:v2 {"id": "agent-onboarding", "name": "页面创建应用与 Agent 接入", "language": "zh", "files": {"jvmscope-server/pom.xml": "ba57dd73dc963d2d1eae7ef7f967b76196c7b208b3fcb9b6d14b47ac41bbdb39", "jvmscope-server/src/main/java/io/jvmscope/server/AdminApi.java": "72a2717b9a52a9630cdcc3fdf41a381b80940c2cc9b63172cda72b24768c6fdd", "jvmscope-ui/src/pages/Apps.vue": "336b8c408c85b384303ca14f03823700874b7b099bb1e0f055953057ce4538a1", "tests/console_smoke.py": "d95c61e3c1fdd0914407d94f3c926af4fda8b11ee65973c0d6dcbbb9f587c87f"}, "aliases": ["Agent 下载", "启动命令"], "issues": []} -->
# 页面创建应用与 Agent 接入

## 验收条件

<!-- understanding-layer:goal -->
管理员可以创建应用，并在创建后随时从应用卡片查看接入信息、下载与当前服务端同批构建的 Agent 和复制启动命令。
<!-- understanding-layer:end-goal -->

## 当前行为

管理员可在应用管理页面创建应用，随时查看接入凭据、下载 Agent、调整地址和复制命令。下载接口返回当前服务端 JAR 中内嵌的 Agent ZIP，并禁止缓存。发布冒烟测试比较管理员登录后实际下载的 ZIP 与本次发行包的 SHA-256。服务端从目录库加载已有应用，也支持通过 jvmscope.apps 按摘要批量预置。Agent 使用自己的上报凭据注册。旧应用的原凭据继续有效，接入页提供可重复查看的凭据，关闭后清除页面显示。显式轮换或删除会撤销此前凭据。

## 变更历史

<!-- understanding-layer:history -->
<a id="change-verify-download-distribution"></a>
<!-- understanding-layer:change verify-download-distribution 19369c67df4cc39498df7c85caa16d7b5c1c10ed90545f7a417d8eee2e15fe79 -->
### 2026-12-03 · 验证下载按钮提供与服务端同批发布的 Agent

下载地址和 SNAPSHOT 文件名在版本之间保持稳定，用发行包的实际字节验收可以发现打包时意外带入旧 ZIP。

**代码版本** git 771ee76+dirty files sha256:e41a04e97224

**当时的验收条件**

管理员可以创建应用，并在创建后随时从应用卡片查看接入信息、下载与当前服务端同批构建的 Agent 和复制启动命令。

**变更后的行为**

管理员可在应用管理页面创建应用，随时查看接入凭据、下载 Agent、调整地址和复制命令。下载接口返回当前服务端 JAR 中内嵌的 Agent ZIP，并禁止缓存。发布冒烟测试比较管理员登录后实际下载的 ZIP 与本次发行包的 SHA-256。服务端从目录库加载已有应用，也支持通过 jvmscope.apps 按摘要批量预置。Agent 使用自己的上报凭据注册。旧应用的原凭据继续有效，接入页提供可重复查看的凭据，关闭后清除页面显示。显式轮换或删除会撤销此前凭据。

**行为变化**

| 场景 | 之前 | 现在 | 证据状态 |
| --- | --- | --- | --- |
| 发布后下载 Agent | 页面已有固定下载链接，控制台冒烟测试检查静态页面和会话。 | 同一测试还会在登录后下载 ZIP，验证内容类型、禁止缓存及与本次 Agent 发行包的 SHA-256 一致。 | 已验证 |

**验证依据**

- **已验证 · 控制台实际下载与同批 Agent ZIP 一致** 打包后的 JAR 在临时端口运行，通过登录会话从页面使用的下载接口拿到与 agent-dist ZIP 一致的文件。
  - run `d3ddce24cad1`
  - **验证方式** python tests/console_smoke.py
  - **验证版本** git 771ee76+dirty files sha256:e41a04e97224
  - 输出摘录

        PASS: downloaded Agent matches distribution SHA-256 cfde5c5fefe5f9ffa8e902b3bbe854838f8c14631ace7fce98949d4727853c27
        PASS: packaged SPA, session login/logout, write protection, application CRUD, config persistence


<a id="change-remove-single-app-seed"></a>
<!-- understanding-layer:change remove-single-app-seed 718e08484bdf6287e394b8bd94d6ac64d34d7bfc1c9d3b62ae779a4ad2756024 -->
### 2026-12-02 · 移除服务端单应用标识和明文凭据配置

管理员在控制台创建应用并获得上报凭据，无需在服务端启动配置中重复填写应用标识和 token。

**变更后的行为**

管理员可在应用管理页面创建应用，随时查看接入凭据、下载 Agent、调整地址和复制命令。服务端从目录库加载已有应用，也支持通过 jvmscope.apps 按摘要批量预置。Agent 使用自己的上报凭据注册。旧应用的原凭据继续有效，接入页提供可重复查看的凭据，关闭后清除页面显示。显式轮换或删除会撤销此前凭据。

**验证依据**

- **已验证 · 页面创建应用、按摘要预置及 Agent 周期上报** 空库可登录并创建应用。使用摘要预置的应用接受 Agent 注册、周期上报并保存数据。
  - **验证方式** 运行 AppRegistryTest、IngestTest、tests/smoke.py 及 tests/console_smoke.py，两个冒烟脚本均使用打包后的服务端。
  - **验证版本** Settings 4e9a19b2，AppRegistry ddc55430
  - 输出摘录

        PASS: agent registration, token isolation, periodic reporting and SQLite persistence


<a id="change-legacy-setup-without-rotation"></a>
<!-- understanding-layer:change legacy-setup-without-rotation 79ea725d3ef1c835de5110a6a7395861a78a3bcaba24ee711a43ddd5fc73b27e -->
### 2026-12-02 · 旧应用直接查看可用接入凭据

旧应用仅存摘要，要求轮换会中断现有 Agent。

**变更后的行为**

管理员登录后，可键入标识并按回车创建应用，随时在应用卡片查看凭据、下载 Agent、调整地址并复制命令。关闭弹窗清除页面上的凭据。新应用始终显示已签发的 token。仅有摘要的旧应用根据目录密钥和原摘要得到稳定的接入凭据，原凭据也继续有效；显式轮换或删除会撤销两者。

**验证依据**

- **已验证 · 旧库升级、重启和轮换** 旧 token 可认证，接入 token 可认证且重启后相同；主动轮换撤销原凭据。浏览器测试通过。
  - **验证方式** AppRegistryTest.legacyAppKeepsItsTokenUntilExplicitRotation，另用浏览器测试查看旧应用凭据和启动命令。
  - **验证版本** AppRegistry b0571dd7
  - 输出摘录

        1 passed (6.7s)


<a id="change-reopen-agent-setup"></a>
<!-- understanding-layer:change reopen-agent-setup 304b8c0a4a7fca62de136bcd17689d03e61ece85c4d55d0a9569181d4215470d -->
### 2026-12-02 · 从应用卡片重新打开接入信息

原实现只在创建和轮换时返回凭据，关闭弹窗后管理员无法再次获取接入命令。

**当时的验收条件**

管理员可以创建应用，并在创建后随时从应用卡片查看接入信息、下载 Agent 和复制启动命令。

**变更后的行为**

创建弹窗支持键盘输入和回车提交。管理员可从每张应用卡片打开接入信息，查看当前 token、下载 Agent、编辑上报地址和复制启动命令。新版创建或轮换的凭据在服务重启后可恢复；旧库仅有摘要时提供带占位符的命令并保留原凭据。关闭弹窗后清除页面显示的凭据。

**验证依据**

- **已验证 · 恢复、轮换及管理权限** 旧库平滑迁移，旧凭据保持有效，新签发及轮换凭据可跨重启读取。仅管理员可读，响应禁止缓存。
  - **验证方式** 运行 AppRegistryTest，并在临时目录启动打包的 JAR 测试管理接口。
  - **验证版本** AppRegistry 9e30c56b，AdminApi f6a5b689
  - 输出摘录

        Tests run: 3, Failures: 0, Errors: 0；admin read 200, no-store; anonymous and agent 401

- **已验证 · 刷新后重开接入信息** 刷新后可在卡片重新查看 token 和启动命令，旧应用可下载并查看模板。
  - **验证方式** 运行 Playwright 管理员会话与应用凭据生命周期用例，使用模拟 API。
  - **验证版本** Apps.vue 0aae9ded
  - 输出摘录

        1 passed (6.5s)


<a id="change-create-dialog-keyboard-input"></a>
<!-- understanding-layer:change create-dialog-keyboard-input c46f411740b38811536990661a6a39bab3b39f7dee7ef8b9a759ccc3e03ecc51 -->
### 2026-12-02 · 修复创建应用弹窗无法键入应用标识

弹窗的焦点管理逻辑通过同级 div 识别内容。原先的 section 会被跳过，点击输入框后焦点被转移到隐藏元素，键入的字符无法进入输入框。

**变更后的行为**

打开创建应用弹窗后，焦点进入应用标识输入框，管理员可以直接键入、点击后继续编辑，并按回车或点击创建提交。SQLite 保存应用标识和凭据摘要。创建和轮换响应提供一次性上报凭据、gRPC 端口和 TLS 状态。弹窗提供完整发行包、可编辑的上报地址和带凭据的 Java 启动命令。关闭弹窗后清除当前显示的凭据。

**验证依据**

- **已验证 · 浏览器逐字输入并提交** 修复前焦点断言失败，修复后全套测试通过。
  - **验证方式** 运行 npm run build 和 Playwright 全部 4 项前端测试。应用凭据测试在模拟 API 上检查初始焦点、点击、逐字键入和回车提交。
  - **验证版本** Apps.vue da27984a；console.spec.ts 7eb49818
  - 输出摘录

        4 passed (7.2s)

- **已验证 · 内嵌前端连接实际服务端** 打开弹窗后可直接键入，点击后可继续输入，回车创建成功，刷新后应用仍在列表内。
  - **验证方式** 使用临时数据目录启动本地打包的服务端 JAR，在 Chrome 登录并创建 order-service，检查创建响应和刷新后的列表。
  - **验证版本** 服务端 JAR 内嵌 Apps.vue da27984a 的构建产物
  - 输出摘录

        POST /api/apps returned 201; order-service persisted after reload.


<a id="change-download-and-launch"></a>
<!-- understanding-layer:change download-and-launch e44e3163bd184da1815675f98b3f9d6d7e2e35ce6e073ecf7843c90531820886 -->
### 2026-12-02 · 在凭据弹窗提供发行包下载和启动命令

接入业务 JVM 时，管理员需要完整的 Agent 及配套 lib，且业务机可达的地址可能与浏览器访问地址不同。

**当时的验收条件**

管理员在页面创建应用或轮换凭据后，可下载 Agent 并使用页面生成的启动命令让业务 JVM 上报数据。

**变更后的行为**

管理员在应用管理中创建应用，SQLite 保存应用标识和凭据摘要。创建和轮换响应提供一次性上报凭据、gRPC 端口和 TLS 状态。弹窗提供完整发行包、可编辑的上报地址和带凭据的 Java 启动命令。关闭弹窗后清除当前显示的凭据。

**验证依据**

- **已验证 · 从空库创建应用并接入真实 JVM** 匿名下载返回 401。登录后的浏览器成功下载，业务 JVM 完成注册并上报指标。
  - **验证方式** 启动打包后的服务端，用 Chrome 登录并创建 orders，下载安装包，核对 ZIP 摘要与构建产物一致，解压后按页面命令运行临时业务 JAR，通过实例接口读取 JVM 指标。另以匿名请求验证下载权限。
  - **验证版本** 工作区 Apps.vue ca1392cb；AdminApi.java 5d6cf1bd
  - 输出摘录

        real browser created orders and downloaded the matching ZIP; generated JVM command registered one instance and reported metrics.

- **已验证 · 轮换后的命令、修改地址及 TLS 参数** 新命令包含轮换后的凭据、自定义端口和 TLS 参数。无效地址禁用复制。四项测试通过。
  - **验证方式** 运行前端 Playwright 测试，使用模拟 API 检查页面命令。
  - **验证版本** 工作区 Apps.vue ca1392cb
  - 输出摘录

        4 passed (7.0s)


**实现与取舍**

服务端构建时内嵌同版本通用 ZIP，由管理接口鉴权后下载。各应用共用发行包，凭据只用于接入命令。
