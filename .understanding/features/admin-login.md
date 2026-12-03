<!-- understanding-layer:v2 {"id": "admin-login", "name": "管理员账号密码登录", "language": "zh", "aliases": [], "issues": []} -->
# 管理员账号密码登录

## 验收条件

<!-- understanding-layer:goal -->
通过配置的账号和密码登录管理控制台。
<!-- understanding-layer:end-goal -->

## 当前行为

启动时从 jvmscope.admin-username 和 jvmscope.admin-password 读取管理员账号和密码，登录成功建立 HttpOnly 会话。脚本可以单独配置管理 API 的 Bearer 凭据。

## 变更历史

<!-- understanding-layer:history -->
<a id="change-configured-account"></a>
<!-- understanding-layer:change configured-account 4dcdef9267187e2d7b1c20bf1fc0b87201811ee84e087a1eecc0329ac215c24a -->
### 2026-12-02 · 启用配置文件中的管理员账号和密码

管理员希望使用独立的账号和密码登录控制台。

**当时的验收条件**

通过配置的账号和密码登录管理控制台。

**变更后的行为**

启动时从 jvmscope.admin-username 和 jvmscope.admin-password 读取管理员账号和密码，登录成功建立 HttpOnly 会话。脚本可以单独配置管理 API 的 Bearer 凭据。

**验证依据**

- **已验证 · 独立配置文件与登录接口** 无效凭据返回 401，配置中的正确组合建立管理员会话，登出后管理接口拒绝访问。
  - **验证方式** python tests/console_smoke.py 在临时配置文件指定账号密码并启动打包后的服务端，测试错误或缺失账号、错误密码、成功登录及登出。
  - **验证版本** AdminApi 4072397f，App.vue 5ecb752b
  - 输出摘录

        PASS: packaged SPA, session login/logout, write protection, application CRUD, config persistence
