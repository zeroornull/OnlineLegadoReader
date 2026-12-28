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

Vite dev server proxies `/api` to `http://127.0.0.1:8080`.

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
