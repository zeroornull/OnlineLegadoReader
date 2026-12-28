# K3s 部署说明（`dev` 命名空间）

本目录提供 `online-reader` 在 K3s 上的 Kustomize 部署清单：SQLite + `10Gi` `local-path` RWO PVC、Traefik `IngressRoute`（复用 `dev` 命名空间中已有的 `*.173114.xyz` 通配符 TLS Secret）、以及同 Pod `chromium-webview` 边车容器。

> 本清单**不包含** `Namespace` 资源，避免覆盖或冲突现有的 `dev` 命名空间（若目标集群尚未创建 `dev`，请先手动执行 `kubectl create namespace dev`）。
> `secret.example.yaml` **刻意排除**在 `kustomization.yaml` 之外，防止占位符密钥被误应用。

## 文件清单

| 文件 | 用途 |
| --- | --- |
| `pvc.yaml` | `10Gi` `local-path` `ReadWriteOnce` PVC，挂载到 `/data` |
| `configmap.yaml` | 应用运行配置（`REQUIRE_INVITE_CODE=false`、串行离线缓存、CDP 地址等） |
| `secret.example.yaml` | 占位符 Secret 模板（不在 `kustomization.yaml` 中，切勿直接 apply） |
| `deployment.yaml` | `Recreate` 策略单副本 Deployment + `chromium-webview` 同 Pod 边车 |
| `service.yaml` | `ClusterIP` Service，仅暴露 `8080`（不暴露 CDP `9222`） |
| `ingressroute.yaml` | Traefik `IngressRoute`（`reader.173114.xyz`），附带可选 HTTP→HTTPS 重定向注释块 |
| `kustomization.yaml` | Kustomize 入口清单 |

## 部署前检查与步骤

### 1. 确认 GHCR 镜像可见性（以及 sidecar 多架构支持）

- 主镜像 `ghcr.io/zeroornull/onlinelegadoreader:latest` 已发布 `linux/amd64`、`linux/arm64` 双架构。
- 若 GHCR package 为私有，先在 `dev` 命名空间创建拉取凭证，再取消 `deployment.yaml` 中 `imagePullSecrets` 的注释：

```bash
kubectl create secret docker-registry ghcr-pull-secret -n dev \
  --docker-server=ghcr.io \
  --docker-username=<github-username> \
  --docker-password=<github-pat-with-read-packages>
```

- 边车镜像 `chromedp/headless-shell:stable` 已核验支持 `linux/amd64` 与 `linux/arm64/v8`（索引摘要 `sha256:4e0b5aa7371da0f37d5aec4287254ee074753ad220a25206332a11459ae2e0b0`）。该镜像 config 未设置 `User`（默认 UID `0` / root）并以 `/headless-shell/run.sh` 启动 `socat`（`9222 -> 127.0.0.1:9223`），因此不要在边车上强行设置 `runAsUser: 10001` 或 `runAsNonRoot: true`。

### 2. 目标节点与硬性 `nodeAffinity`（已填写）

- 已按确认启用 `deployment.yaml` 中的硬性 `affinity.nodeAffinity.requiredDuringSchedulingIgnoredDuringExecution`，固定调度到 Oracle ARM 节点：
  `kubernetes.io/hostname In [dev-eu-k3sa-05-de-oracle-arm-4c24g-frankfurt]`（`arm64`，约 `8.3 GiB` 可用内存）。
- 如需迁移节点，请先确认 K3s `local-path` RWO PVC 数据备份后再调整该节点名。

### 3. 创建 `online-reader-secrets`

`AUTH_SECRET`（至少 32 字符随机值）与 `SOURCE_STATE_ENC_KEY`（32 字节 Base64 或 64 位 hex）**必须互不相同**：

```bash
kubectl create secret generic online-reader-secrets -n dev \
  --from-literal=AUTH_SECRET="$(openssl rand -hex 32)" \
  --from-literal=SOURCE_STATE_ENC_KEY="$(openssl rand -base64 32)"
```

### 4. `*.173114.xyz` TLS Secret 名称（已填写）

- `ingressroute.yaml` 已填写 `dev` 命名空间中已有的通配符 TLS Secret 名称：`tls.secretName: wildcard-173114-xyz`（与 `dev` 中现有 `IngressRoute` 一致）。
- 如需再次核对或确认证书状态，可执行：

```bash
kubectl get secret -n dev --field-selector type=kubernetes.io/tls
```

- 如需 HTTP→HTTPS 自动跳转，可同时取消文件末尾 `Middleware` 与 `online-reader-http` 的注释。

### 5. 渲染检查并应用

```bash
kubectl kustomize deploy/k3s/
kubectl apply -k deploy/k3s/
kubectl -n dev rollout status deploy/online-reader
```

### 6. 注册首个管理员后收紧邀请码

- 应用中**第一个注册的用户会自动成为 `ADMIN`**（参见 `AuthService.kt`）。
- 当前 `configmap.yaml` 中 `REQUIRE_INVITE_CODE` 按确认设为 `"false"`；由于服务通过公网域名 `https://reader.173114.xyz` 暴露，建议部署完成后**立即注册管理员账号**，随后将 `configmap.yaml` 的 `REQUIRE_INVITE_CODE` 改为 `"true"` 并重新应用重启：

```bash
kubectl apply -k deploy/k3s/
kubectl -n dev rollout restart deploy/online-reader
```

## 运维与安全备注

- **SQLite 存储约束**：`deployment.yaml` 必须保持 `replicas: 1` 与 `strategy.type: Recreate`，切勿改为 `RollingUpdate`。
- **同 Pod 边车隔离说明**：`chromium-webview` 与 `online-reader` 共享 Pod 网络命名空间，Chromium 进程可访问 `127.0.0.1:8080`；当前依赖应用鉴权与 `CdpWebViewFetcher` 的 `Fetch.enable` 请求拦截防护。如需更强隔离，可将边车拆为独立 `Deployment` + `Service`，并通过 `NetworkPolicy` 阻断其访问 `online-reader:8080`、回环、RFC1918、CGNAT、IMDS（`169.254.0.0/16`）及对应 IPv6 段。
- **节省 1Gi 内存**：若不需要 `webView` 书源，可移除 `deployment.yaml` 中的 `chromium-webview` 容器与 `tmp` 卷，并删除 `configmap.yaml` 中的 `WEBVIEW_CDP_URL`。
- **资源预算**：单 Pod 总计 `requests: 200m CPU / 512Mi`，`limits: 2000m CPU / 1.75Gi`（`online-reader` `256Mi/768Mi`，`chromium-webview` `256Mi/1Gi`）。
- **固定版本**：`online-reader` 当前使用 `:latest`（配合 `imagePullPolicy: Always`），生产稳定后建议改为 `sha-...` 或版本标签；`chromium-webview` 也可固定到上方的 `@sha256:...` 摘要。
