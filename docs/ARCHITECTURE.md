# online-reader 架构设计与 MVP 分期开发方案

> 定稿日期：2026-12-26
> 决策来源：业主在聊天中确认 `1C / 2D / 3A / 4B`，随后确认前端用 **Vue 3**、允许复用/移植 **GPL-3.0** 的 Legado 解析引擎代码

## 1. 已锁定决策

| 维度 | 决策 |
| --- | --- |
| 书源兼容范围 | **1C** — 尽量完整兼容安卓版「阅读（Legado 3.0）」全部书源（含 CSS / XPath / JSONPath / 正则 / Rhino JS 与可选 `webView`） |
| 技术栈 | **2D** — **Kotlin (JVM) + Ktor** 后端 + **Vue 3 + TypeScript** 前端（已确认） |
| 多用户书源模式 | **3A** — **管理员维护公共源池 + 允许用户补充私有源**（公共书源与章节缓存共享；书架、进度、书签、Cookie、登录态按用户严格隔离） |
| 本地电子书 | **4B** — **第一版即支持本地 TXT / EPUB 上传与在线阅读** |

> **开源许可（已确认）**：允许复用/移植 `Legado` / `kukume/legado-web` 核心解析代码，本仓库采用 **GPL-3.0** 许可（详见根目录 `LICENSE`）。

---

## 2. 技术栈与版本基线（2026-12）

### 后端（JVM）
- **JDK**：`JDK 25 (LTS)`（虚拟线程已成熟、`Compact Object Headers` 降内存、`ScopedValue` 替代 `ThreadLocal`；保守回退 `JDK 21 LTS`）
- **Kotlin**：`2.5.x`（若复用既有解析库，以该库兼容的 2.x 版本为准）
- **Web 框架**：`Ktor 3.6.x`（Netty 或 CIO，全协程异步）
- **数据库与 ORM**：`JetBrains Exposed 1.6.x`（`org.jetbrains.exposed.v1.*`）
  - 默认单机 / NAS：**SQLite（WAL + `synchronous=NORMAL`）**
  - 多人高并发写：无缝切换 **PostgreSQL**
- **HTTP 抓取客户端**：全局复用连接池（OkHttp 或 Ktor Client CIO/OkHttp 引擎），支持 HTTP/2、Keep-Alive、gzip/br/zstd 与合理 DNS 缓存
- **JS 与解析引擎**：
  - `org.mozilla:rhino` `1.9.x`（不建议走 GraalVM Native Image——Rhino 动态生成字节码与之冲突；如需极低内存原生二进制需改用 GraalJS，但兼容度略低于 Rhino）
  - HTML/CSS：`jsoup`；XPath：`JsoupXpath` 或同类库；JSONPath：`json-path`；编码探测：`juniversalchardet` / `ICU4J`（准确识别 GBK / GB18030 / UTF-8）
  - 可选容器：**无头 Chromium（CDP）** Sidecar（默认关闭），仅用于 Legado `webView` 动态页面书源
- **缓存**：
  - L1：内存热缓存（`Caffeine`）— 热门书目录、近期章节正文、已编译书源规则/JS
  - L2：落盘共享缓存 — 提取后的**纯正文**按压缩格式（Zstd/LZ4）存入独立缓存库/目录，不存巨型原始 HTML
- **安全与鉴权**：密码 `Argon2id` 或 `Bcrypt`，Session/JWT + 邀请码注册 + API Key（预留插件/外部客户端同步）

### 前端（Web + PWA）
- **核心框架**：`Vue 3 + Vite + TypeScript + Pinia`
- **UI 组件**：`Naive UI` 或 `Tailwind CSS` + 自定义阅读排版样式
- **本地书渲染**：
  - **EPUB**：前端接入 `foliate-js`（流式加载/分页/CFI 精确进度/目录高亮）
  - **TXT**：后端分章与编码归一 + 前端按章阅读/预取
- **性能与离线**：目录虚拟滚动 + `IndexedDB` 本地章缓存 + Service Worker（PWA 手机全屏阅读）

### 实际落地解析基线（Phase 1 脚手架实测版本）

以下为当前开发环境与构建文件实际锁定并验证通过的依赖基线：

| 组件 | 实测 / 锁定版本 | 说明 |
| --- | --- | --- |
| 本地 JDK | Temurin OpenJDK `25.0.5.1` LTS | 与目标 JDK 25 LTS 一致；Docker 运行时启用 `-XX:+UseCompactObjectHeaders` |
| Gradle | `9.8.2`（通过 `server/gradlew` 托管） | 支持 JDK 25，无需全局安装 Gradle |
| Kotlin | `2.5.0` | 稳定版，配合 `kotlinx-serialization-json 1.13.0` |
| Ktor Server | `3.6.3`（CIO 引擎） | 协程原生、轻量依赖、SSE/Auth/Static 全覆盖 |
| JetBrains Exposed | `1.6.2`（`org.jetbrains.exposed.v1.*`） | SQLite `3.55.0.0`（WAL + `synchronous=NORMAL`）+ PostgreSQL `42.7.15` + HikariCP `7.1.0` |
| Rhino JS | `1.9.3`（`org.mozilla:rhino`） | 启用严格 `ClassShutter` 与指令计数/超时守卫 |
| 抓取与解析 | OkHttp `5.5.1`、jsoup `1.24.1`、`juniversalchardet 2.5.2` | 强制经由自定义 DNS + 跳转逐跳校验的 SSRF 守卫 |
| 缓存与压缩 | Caffeine `3.3.1`、`zstd-jni 1.6.0-3` | L1 内存 + L2 Zstd 压缩正文落盘 |
| 密码与日志 | `at.favre.lib:bcrypt 0.10.2`、Logback `1.6.10` | BCrypt 密码哈希 + HMAC-SHA256 Token 骨架 |
| 前端工具链 | Node `v24.24.0` / npm `12.2.3` / pnpm `12.18.0` | `vue 3.5.48`、`vite 8.4.6`、`typescript 5.8.3`、`vue-tsc 3.4.5`、`pinia 4.1.1`、`vue-router 5.7.7`、`vite-plugin-pwa 2.0.0`、`foliate-js 1.0.1` |

---

## 3. 核心架构与模块划分

采用 **模块化单体（Gradle Multi-Project）**，避免过早微服务化：

```text
online-reader/
├── server/
│   ├── app-api/          # Ktor 路由、鉴权、SSE 流式搜索、管理后台 API、静态资源托管
│   ├── core-source/      # Legado 3.0 书源解析、Rhino 沙箱、java/source/cookie/cache 桥接、规则预编译缓存
│   ├── core-crawler/     # 全局 HTTP 连接池、SSRF 守卫、单域名限流、熔断与健康度评分、SingleFlight 合并
│   ├── core-localbook/   # TXT 自动编码/智能分章、EPUB 元数据/封面/目录解析、安全文件存储与 HTTP Range 下载
│   ├── core-cache/       # L1 Caffeine + L2 Zstd 落盘共享章节缓存、异步预取调度器
│   └── core-db/          # Exposed Schema 与迁移（SQLite WAL / PostgreSQL）、用户/书架/进度/书源/权限
├── web/                  # Vue 3 + Vite + TS + Pinia + PWA + foliate-js
├── deploy/               # Dockerfile（多阶段构建 + JDK 25 参数）、docker-compose.yml（含可选 Chromium profile）
└── docs/                 # 架构、API 契约、书源安全规范、部署说明
```

### 多用户与公共/私有书源模型（3A）
- **书源表（`book_sources`）**：
  - `scope`: `PUBLIC`（仅管理员增删改查/上下架/测速）| `PRIVATE`（仅归属 `owner_id` 可见可用）
  - `owner_id`: `NULL`（公共）或用户 ID（私有）
  - `enabled` / `health_score` / `avg_latency_ms` / `fail_streak`（自动降权熔断）
- **用户隔离边界**：
  - **共享**：`PUBLIC` 书源定义、`PUBLIC` 书源抓出来的目录与章节正文缓存（去重键 `sourceId + bookKey + chapterUrl`）。
  - **严格按 `user_id` 隔离**：书架、阅读进度/书签/高亮、阅读排版偏好、私有书源（及其缓存）、目标站点 Cookie/登录 Header/书源变量（`user_id + source_id`）、上传的本地电子书文件与元数据（除非后续主动做分享）。
- **配额保护**：普通用户限制私有书源数量、搜索并发度、本地书上传单文件大小与总配额。

### 本地电子书链路（4B）
- **上传安全**：校验魔数/MIME 与后缀（仅 `.txt` / `.epub`）、大小限制、路径穿越防护（UUID 重命名落盘，不暴露真实文件路径）、EPUB 防 Zip Bomb（限制解压体积与条目数）。
- **TXT**：入库时探测编码（GB18030/UTF-8/UTF-16 等）→ 统一转 UTF-8 → 异步正则智能分章建立字节偏移索引（或按章切分落盘），大文件（如 50MB）不整本读入内存。
- **EPUB**：后端提取元数据/封面/校验包体并落盘，前端 `foliate-js` 按需加载（支持 `Range` 请求），进度同时保存 `CFI` 与百分比，实现多端精准续读。

---

## 4. “极致性能”关键设计

1. **流式聚合搜索（SSE）**：搜索请求发起后，按书源健康度分批并发抓取，**每出一个结果立刻通过 SSE 推送前端**；单源超时（默认 3~5s）即丢弃。
2. **并发控制 + 单域名限流 + 熔断**：全站信号量控并发，按目标域名做速率限制防封 IP；连续失败书源自动进入冷却熔断窗口。
3. **SingleFlight 请求合并**：多用户同时点开同一本公共书的同一章时，后端只对外抓 1 次，其它请求等待复用结果。
4. **三级缓存 + 异步预取**：
   - `IndexedDB`（前端已看/预取）→ `Caffeine`（后端热缓存）→ `L2 Zstd`（共享落盘）→ 源站抓取；
   - 打开第 `N` 章时低优先级异步预取 `N+1`、`N+2`，体感接近本地翻书秒开。
5. **纯规则短路 + 预编译缓存**：能用 CSS/XPath/JSONPath/正则完成的步骤绝不启动 Rhino；按 `sourceHash` 缓存编译后的正则、选择器和 JS 编译结果。
6. **隔离 JS 执行池**：书源 JS 跑在独立有界执行池，硬限制超时（如 2s）、栈深度/指令计数与内存，防死循环拖垮正常阅读。
7. **进度写入防抖**：前端 3~5s 防抖或切章时上报进度；SQLite 开 `WAL + synchronous=NORMAL`。
8. **前端虚拟滚动**：几千章目录使用虚拟列表，阅读页零布局抖动。
9. **JVM 启动基线**：`-XX:+UseCompactObjectHeaders` + 合理堆上限（如 `-Xmx512m`~`-Xmx1g`，按部署机器调整）+ 分代 G1GC 或 ZGC。

---

## 5. 安全边界（不可省略）

1. **SSRF 守卫**：出站 HTTP 客户端在 DNS 解析后校目标 IP，拒绝环回、私有网段、链路本地、云元数据地址（覆盖 30x 重定向每一跳，且禁用非 `http/https` 协议）；如需代理可由管理员白名单配置。
2. **Rhino 沙箱加固**：启用严格 `ClassShutter` 白名单（禁止 `java.io.File`、`java.lang.Runtime`、`ProcessBuilder`、反射、`javax.script` 等危险类），叠加指令计数中断与超时。
3. **HTML/XSS 消毒**：正文与书源简介入前端渲染前做严格过滤/纯文本化（`DOMPurify` 或按段落纯文本渲染），绝不直接 `v-html` 注入未清洗的第三方网页。
4. **合规边界**：项目定位纯阅读工具壳，仓库与镜像**不内置任何小说内容或商业书源**。
5. **可选 Chromium Sidecar**：独立网络隔离，禁止访问后端管理端口及宿主机内网。

---

## 6. 核心数据表（最小集合）

- `users`（`id`, `username`, `password_hash`, `role` [`ADMIN`/`USER`], `quota_bytes`, `disabled`, `created_at`）
- `invite_codes`（`code`, `max_uses`, `used_count`, `expires_at`, `created_by`）
- `book_sources`（`id`, `scope`, `owner_id`, `source_url`, `name`, `group`, `raw_json`, `source_hash`, `enabled`, `health_score`, `avg_latency_ms`, `fail_streak`, `updated_at`）
- `user_source_state`（`user_id`, `source_id`, `cookies_enc`, `variables_json`, `login_header_enc`, `updated_at`）
- `books`（`id`, `type` [`ONLINE`/`LOCAL_TXT`/`LOCAL_EPUB`], `owner_id`, `source_id`, `book_url`, `name`, `author`, `cover_url`, `intro`, `file_path`, `file_hash`, `file_size`, `latest_chapter`, `updated_at`）
- `bookshelf_items`（`user_id`, `book_id`, `group_name`, `progress_chapter_idx`, `progress_cfi`, `progress_pct`, `progress_text_pos`, `last_read_at`, `has_update`）
- `chapter_cache`（`cache_key`, `book_key`, `chapter_idx`, `title`, `content_zstd`, `fetched_at`）
- `user_bookmarks`（`id`, `user_id`, `book_id`, `chapter_idx`, `locator`, `excerpt`, `note`, `created_at`）

---

## 7. 分期开发计划

### Phase 1 — 脚手架与核心闭环（MVP）
1. 搭建 Gradle 多模块（JDK 25 + Kotlin + Ktor 3.6 + Exposed 1.6 + SQLite WAL）与 Vue 3 + Vite + TS + PWA 前端骨架，提供 Docker Compose 一键启动。
2. 完成账号体系（首注册自动管理员、邀请码开关、登录鉴权、`ADMIN`/`USER` 角色隔离）及基础管理后台。
3. 接入/移植 Legado 3.0 书源引擎（`core-source`）与基础 Rhino 白名单沙箱、SSRF 守卫；支持管理员公共源导入/编辑/启停与用户私有源增删。
4. 实现 SSE 流式聚合搜索、SingleFlight、目录/正文抓取、L1+L2 共享缓存与异步预取（`N+1`/`N+2`）。
5. 完成 Web 阅读器（翻页/滚动双模式、主题字号行距、目录虚拟滚动、进度防抖同步、`IndexedDB` 缓存）。
6. 同期完成本地 **TXT（编码探测 + 智能分章）** 与 **EPUB（校验入库 + `foliate-js` 阅读 + CFI 进度）** 上传与阅读闭环。

### Phase 2 — 多用户增强与完整兼容打磨
1. 书源规则在线调试器（单源搜索/详情/目录/正文逐步骤日志）与批量健康度巡检/测速。
2. 一键换源、缺章/失效自动回退候选源、追更后台定时任务与更新标记。
3. 完整 `user_source_state` 登录/Cookie/变量隔离 + 加密落库；私有源与本地书配额限制。
4. 可选无头 Chromium（CDP）Sidecar 支持 `webView` 类书源（`docker-compose --profile webview` 按需启用）。
5. PostgreSQL 适配与迁移校验、API 限流与基础审计日志。

### Phase 3 — 阅读体验与生态扩展
1. 高亮/笔记/书签云同步与导出（Markdown/TXT）。
2. 朗读（Web Speech API / 可选后端 TTS）、阅读时长统计。
3. 书源订阅 URL 定时同步（公共源池由管理员维护、自动 diff/回滚）。
4. API Key 开放接口（可选对接浏览器扩展/外部阅读客户端）。
5. 压测基准（并发搜索、热门章并发击穿、大 TXT 50MB、Rhino 异常脚本隔离验证）。

---

## 8. 补充确认结果

1. 前端：**Vue 3**（已确认）。
2. 开源协议：**允许复用/移植 GPL-3.0 的 Legado 引擎代码**，本项目采用 **GPL-3.0**（已确认）。
