# online-reader

Self-hosted, multi-user web reader shell designed for **Legado 3.0** book-source compatibility and local **TXT / EPUB** reading.

> **Compliance Notice**
> This repository is an **empty reader shell**. It ships **no copyrighted books, no built-in book sources, and no third-party content**. Users and instance administrators are solely responsible for any book sources or local files they import.

## Architecture Highlights

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for full architecture decisions and phased milestones.

- **Backend (`server/`)**: Modular monolith on **JDK 25 LTS + Kotlin + Ktor + Exposed + Rhino**
  - `app-api`: Ktor HTTP/SSE API, auth (`ADMIN`/`USER`, first-user-admin, invite codes), SPA static fallback
  - `core-db`: Exposed schema & DB factory (SQLite WAL + `synchronous=NORMAL` by default, PostgreSQL switch via env)
  - `core-source`: Legado 3.0 book-source models, sandboxed Rhino JS engine (`ClassShutter` + instruction/time limit), rule cache & bridge interfaces
  - `core-crawler`: Shared OkHttp client with DNS-level SSRF guard (blocks loopback, private, link-local, multicast, cloud metadata across redirects), per-host rate limiter/circuit breaker, and `SingleFlight` deduplicator
  - `core-cache`: L1 Caffeine + L2 Zstd-compressed chapter cache
  - `core-localbook`: Streaming TXT charset detection & chapter splitter; EPUB magic/size/Zip-Bomb validator with UUID storage
- **Frontend (`web/`)**: **Vue 3 + Vite + TypeScript + Pinia + Vue Router + PWA + `foliate-js`**
- **Deployment (`deploy/`)**: Multi-stage Docker build (Node + JDK 25 with `-XX:+UseCompactObjectHeaders`) and Docker Compose with an optional network-isolated Chromium CDP `webview` sidecar profile.

## Repository Layout

```text
online-reader/
├── docs/ARCHITECTURE.md
├── server/
│   ├── app-api/
│   ├── core-db/
│   ├── core-source/
│   ├── core-crawler/
│   ├── core-cache/
│   └── core-localbook/
├── web/
├── deploy/
│   ├── Dockerfile
│   └── docker-compose.yml
├── .env.example
├── LICENSE                  # GNU General Public License v3.0
└── README.md
```

## Quick Start

### 1. Environment Configuration

```bash
cp .env.example .env
# Edit .env and set a strong AUTH_SECRET before exposing to any network.
```

> **Local TUN / Fake-IP Proxy (optional):** If self-hosting behind Clash/Mihomo/Sing-box in Fake-IP mode, you may opt in via `SSRF_ALLOW_FAKE_IP=true` (allows only RFC 2544 `198.18.0.0/15` and RFC 5180 `2001:2::/48`; real private, loopback, and metadata ranges stay blocked) and/or configure `OUTBOUND_PROXY_URL=http://127.0.0.1:7890` (plaintext `http://host:port` with optional Basic auth). Leave `SSRF_ALLOW_FAKE_IP=false` on public cloud servers.

> **Automated Book-Source Maintenance (optional):** Scheduled subscription sync is enabled by default (`AUTO_SUBSCRIPTION_SYNC_ENABLED=true`, checked every `AUTO_SUBSCRIPTION_SYNC_CHECK_MINUTES=5` minutes; only syncs enabled subscriptions with `syncIntervalMinutes >= 15`). Scheduled PUBLIC source probing is opt-in (`AUTO_PROBE_ENABLED=false`, `AUTO_PROBE_INTERVAL_HOURS=12`, `AUTO_PROBE_FAILURE_THRESHOLD=3`, `AUTO_PROBE_KEYWORD=星`). See `.env.example` for valid bounds.

> **Fast Staged Search & Cache (optional):** Search streams prioritized Top-N batches (`SEARCH_DEFAULT_LIMIT=30`, `SEARCH_DEFAULT_BUDGET_MS=8000`, `SEARCH_MAX_CONCURRENCY=24`, `SEARCH_PER_SOURCE_TIMEOUT_MS=2500`) ordered by probe health and latency, with short-TTL tenant-isolated caching (`SEARCH_CACHE_TTL_SECONDS=300`, set `0` to disable). See `.env.example` for clamping ranges.

### 2. Local Development

#### 本地开发模式（前后端热重载 + 重启不掉登录）

使用 [`scripts/dev.ps1`](scripts/dev.ps1) 启动本地开发实例，避免每次重启生成新的随机密钥导致浏览器登录态失效或加密书源状态无法解密：

```powershell
# 默认：真前后端热重载开发模式
#   Frontend (Vite HMR) : http://127.0.0.1:5173/
#   Backend  (Ktor dev) : http://127.0.0.1:8080/（/api 含 SSE 自动代理，server/ 源码变更自动重编重启）
.\scripts\dev.ps1

# 仅启动后端或仅启动前端
.\scripts\dev.ps1 -BackendOnly
.\scripts\dev.ps1 -FrontendOnly

# 单进程 shadowJar 预览模式（构建 web\dist + shadowJar 后用 java -jar 启动）
.\scripts\dev.ps1 -Jar -Build

# 后续直接重启单进程预览（不重新构建）
.\scripts\dev.ps1 -Jar

# 仅生成/校验 data\.dev-env、检查依赖工具并打印非敏感配置，不启动服务
.\scripts\dev.ps1 -NoStart

# 可选：指定其他数据目录或端口
.\scripts\dev.ps1 -DataDir D:\path\to\temp-data -BackendPort 18180 -FrontendPort 18173 -NoStart
```

- **热重载策略**：
  - 前端使用 Vite HMR（`http://127.0.0.1:5173/`），`vite-plugin-pwa` 的 `devOptions.enabled` 保持 `false` 避免旧 Service Worker 拦截开发资源；`/api`（含 SSE `/api/search/stream`）通过 Vite 代理转发至后端（`changeOrigin: false`、关闭代理超时）。
  - 后端使用 `server\gradlew.bat :app-api:run --no-daemon -Pdev`（仅开发运行传 `-Dio.ktor.development=true`，不打入生产 `shadowJar`）。由于项目采用 `embeddedServer(CIO)` 且在 Windows 上 SQLite WAL 文件锁与 OkHttp / Rhino / 调度器线程不适合进程内热替换 classloader，因此监听 `server/` 源码变化并执行防抖后的**干净重编 + 进程重启**，确保零锁泄漏、零残留进程。
  - **首次切换到 `:5173` 需重新登录一次**：`http://127.0.0.1:5173/` 与 `http://127.0.0.1:8080/` 属于不同浏览器源（`localStorage` 按源隔离）；在 `:5173` 登录后，凭证会借助 `data\.dev-env` 在后续重启间持续有效。
- **持久化密钥 (`data\.dev-env`)**：首次运行时使用加密安全随机数生成 `AUTH_SECRET`（64 位小写十六进制 / 32 字节）和 `SOURCE_STATE_ENC_KEY`（Base64 / 32 字节），以 UTF-8（无 BOM）写入 `data\.dev-env`；之后每次启动原样复用，重启不会让现有会话或加密的 `user_source_state` 失效。
- **保密与忽略**：`/data/` 已在 `.gitignore` 中忽略，`scripts/dev.ps1` 绝不会向终端打印密钥内容（且不会将密钥传给 Vite 前端进程；共享设备请注意收紧 `data\.dev-env` 文件权限）。
- **本地默认参数**：默认设置 `HOST=127.0.0.1`、`PORT=8080`、`DB_TYPE=sqlite`、`DATA_DIR=<repo>\data`、`STATIC_WEB_DIR=<repo>\web\dist`、`REQUIRE_INVITE_CODE=true`、`SSRF_ALLOW_FAKE_IP=true`、`AUTO_SUBSCRIPTION_SYNC_ENABLED=true`、`AUTO_PROBE_ENABLED=false`，并在 `data\.dev-env` 未设置时默认 `TOKEN_TTL_SECONDS=2592000`（30 天）。非密钥配置可在 `data\.dev-env` 或调用方环境变量中覆盖（显式传入 `-BackendPort` 时以参数为准）。
- **不影响生产安全默认**：生产环境仍强制要求显式 `AUTH_SECRET`、`ALLOW_DEV_EPHEMERAL_SECRET=false`、`allowPrivateHosts=false`，且生产 `shadowJar` 保持严格的 CSP/CORS 默认值与关闭 `io.ktor.development`。

**Backend (JDK 25+):**

```bash
cd server
./gradlew test
./gradlew :app-api:run
```

On Windows PowerShell:

```powershell
cd server
.\gradlew.bat test
.\gradlew.bat :app-api:run
```

Running the packaged fat JAR directly on JDK 25 (with `--enable-native-access=ALL-UNNAMED` to suppress the SQLite JDBC native-access warning):

```bash
cd server
./gradlew :app-api:shadowJar
java --enable-native-access=ALL-UNNAMED -jar app-api/build/libs/online-reader-server-all.jar
```

**Frontend (Node 20+):**

```bash
cd web
npm install
npm run dev
```

Vite dev server listens on `http://127.0.0.1:5173/` and proxies `/api` (including SSE `/api/search/stream`) to `VITE_API_PROXY_TARGET` (default `http://127.0.0.1:8080`).

### 3. Docker Compose

```bash
docker compose -f deploy/docker-compose.yml up --build -d
```

Optional isolated Chromium CDP sidecar (for Legado `webView` sources):

```bash
docker compose -f deploy/docker-compose.yml --profile webview up --build -d
```

## License

Licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE).
