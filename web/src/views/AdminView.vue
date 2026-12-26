<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type AdminDiagnosticsResponse,
  type ApiKeyDto,
  type HealthResponse,
  type InviteCodeDto,
} from '../api/client'
import StatusBanner from '../components/StatusBanner.vue'
import { useSourcesStore } from '../stores/sources'
import { formatDateTime, formatHitRate, formatSize } from '../utils/format'

const sourcesStore = useSourcesStore()

const health = ref<HealthResponse | null>(null)
const healthError = ref('')
const healthLoading = ref(true)

const invites = ref<InviteCodeDto[]>([])
const invitesLoading = ref(true)
const maxUses = ref(5)
const ttlHours = ref(72)
const creating = ref(false)
const copiedCode = ref('')
const error = ref('')
const notice = ref('')

// Diagnostics
const diagnostics = ref<AdminDiagnosticsResponse | null>(null)
const diagLoading = ref(true)
const diagError = ref('')
const diagUnavailable = ref('')

// API Keys (matches server ALLOWED_API_KEY_SCOPES)
const availableScopes = [
  'read',
  'search',
  'bookshelf:read',
  'bookshelf:write',
  'books:read',
  'sources:read',
] as const
const apiKeys = ref<ApiKeyDto[]>([])
const keysLoading = ref(true)
const keysError = ref('')
const keysNotice = ref('')
const keysUnavailable = ref('')
const newKeyName = ref('')
const newKeyScopes = ref<string[]>(['read', 'search', 'bookshelf:write'])
const newKeyTtlDays = ref<number>(30)
const creatingKey = ref(false)
const revealedPlaintextKey = ref('')
const copiedKey = ref(false)

async function loadHealth() {
  healthLoading.value = true
  healthError.value = ''
  try {
    health.value = await api.health()
  } catch (e) {
    healthError.value = e instanceof Error ? e.message : '服务健康检查失败'
  } finally {
    healthLoading.value = false
  }
}

async function loadDiagnostics() {
  diagLoading.value = true
  diagError.value = ''
  diagUnavailable.value = ''
  try {
    diagnostics.value = await api.getAdminDiagnostics()
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      diagUnavailable.value = '后端尚未启用管理员诊断接口（GET /api/admin/diagnostics）。'
    } else {
      diagError.value = e instanceof Error ? e.message : '加载诊断数据失败'
    }
  } finally {
    diagLoading.value = false
  }
}

async function loadApiKeys() {
  keysLoading.value = true
  keysError.value = ''
  keysUnavailable.value = ''
  try {
    apiKeys.value = await api.listApiKeys()
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      keysUnavailable.value = '后端尚未启用 API Key 接口（/api/keys）。'
    } else {
      keysError.value = e instanceof Error ? e.message : '加载 API Key 列表失败'
    }
  } finally {
    keysLoading.value = false
  }
}

function toggleKeyScope(scope: string) {
  if (newKeyScopes.value.includes(scope)) {
    if (newKeyScopes.value.length > 1) {
      newKeyScopes.value = newKeyScopes.value.filter((s) => s !== scope)
    }
  } else {
    newKeyScopes.value = [...newKeyScopes.value, scope]
  }
}

async function createApiKey() {
  const name = newKeyName.value.trim()
  if (!name || creatingKey.value) return
  creatingKey.value = true
  keysError.value = ''
  keysNotice.value = ''
  revealedPlaintextKey.value = ''
  copiedKey.value = false
  try {
    const res = await api.createApiKey({
      name,
      scopes: newKeyScopes.value,
      ttlDays: newKeyTtlDays.value > 0 ? newKeyTtlDays.value : null,
    })
    apiKeys.value = [res.apiKey, ...apiKeys.value]
    revealedPlaintextKey.value = res.plaintextKey
    newKeyName.value = ''
    keysNotice.value = `已创建 API Key「${res.apiKey.name}」，请立即复制并妥善保存明文密钥。`
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      keysUnavailable.value = '后端尚未启用 API Key 创建接口（POST /api/keys）。'
    } else {
      keysError.value = e instanceof Error ? e.message : '创建 API Key 失败'
    }
  } finally {
    creatingKey.value = false
  }
}

async function copyPlaintextKey() {
  if (!revealedPlaintextKey.value) return
  try {
    await navigator.clipboard.writeText(revealedPlaintextKey.value)
    copiedKey.value = true
    setTimeout(() => {
      copiedKey.value = false
    }, 2000)
  } catch {
    keysNotice.value = '无法自动访问剪贴板，请手动选中上方密钥复制。'
  }
}

function dismissPlaintextKey() {
  revealedPlaintextKey.value = ''
  copiedKey.value = false
}

async function revokeApiKey(keyItem: ApiKeyDto) {
  keysError.value = ''
  keysNotice.value = ''
  try {
    await api.revokeApiKey(keyItem.id)
    apiKeys.value = apiKeys.value.map((k) =>
      k.id === keyItem.id ? { ...k, revoked: true } : k,
    )
    keysNotice.value = `已吊销 API Key「${keyItem.name}」`
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      keysUnavailable.value = '后端尚未启用 API Key 吊销接口（DELETE /api/keys/{id}）。'
    } else {
      keysError.value = e instanceof Error ? e.message : '吊销 API Key 失败'
    }
  }
}

function sourceLabelById(sourceId: string): string {
  const numId = Number(sourceId)
  const found = Number.isFinite(numId)
    ? sourcesStore.items.find((s) => s.id === numId)
    : undefined
  return found ? found.name : `#${sourceId}`
}

function circuitBadgeClass(state: string): string {
  if (state === 'CLOSED') return 'badge-public'
  if (state === 'HALF_OPEN') return 'badge-warn'
  return 'badge-danger'
}

function healthColor(score: number): string {
  if (score >= 80) return '#16a34a'
  if (score >= 50) return '#d97706'
  return '#dc2626'
}

async function loadInvites() {
  invitesLoading.value = true
  error.value = ''
  try {
    invites.value = await api.listInvites()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加载邀请码失败'
  } finally {
    invitesLoading.value = false
  }
}

async function generateInvite() {
  creating.value = true
  error.value = ''
  notice.value = ''
  try {
    const created = await api.createInvite(maxUses.value, ttlHours.value)
    invites.value = [created, ...invites.value]
    notice.value = `已生成邀请码：${created.code}`
  } catch (e) {
    error.value = e instanceof Error ? e.message : '生成邀请码失败'
  } finally {
    creating.value = false
  }
}

async function copyCode(code: string) {
  try {
    await navigator.clipboard.writeText(code)
    copiedCode.value = code
    setTimeout(() => {
      if (copiedCode.value === code) copiedCode.value = ''
    }, 2000)
  } catch {
    notice.value = `请手动复制邀请码：${code}`
  }
}

async function revokeInvite(code: string) {
  error.value = ''
  notice.value = ''
  try {
    await api.deleteInvite(code)
    invites.value = invites.value.filter((i) => i.code !== code)
    notice.value = `已吊销邀请码：${code}`
  } catch (e) {
    if (isOptionalEndpointError(e)) {
      notice.value = '后端尚未启用邀请码吊销接口（DELETE /api/admin/invites/{code}），待 app-api 联调后生效。'
    } else {
      error.value = e instanceof Error ? e.message : '吊销失败'
    }
  }
}

function isExpired(item: InviteCodeDto): boolean {
  return item.expiresAt !== null && item.expiresAt < Date.now()
}

onMounted(() => {
  void Promise.all([loadHealth(), loadInvites(), loadDiagnostics(), loadApiKeys(), sourcesStore.load(true)])
})
</script>

<template>
  <section class="stack">
    <div class="page-header">
      <div>
        <h1 class="page-title">管理员控制台</h1>
        <p class="muted" style="margin: 2px 0 0; font-size: 0.88rem">
          仅管理员（ADMIN）可见 · 服务健康状态、邀请码与公共书源池管理
        </p>
      </div>
      <RouterLink :to="{ path: '/sources', query: { tab: 'manage', scope: 'PUBLIC' } }">
        <button type="button">管理公共书源池</button>
      </RouterLink>
    </div>

    <!-- Service health & quick stats -->
    <div class="stats-grid">
      <div class="card stat-card">
        <div class="row" style="justify-content: space-between">
          <span class="muted" style="font-size: 0.84rem">服务状态（/api/health）</span>
          <button type="button" class="btn-ghost btn-xs" :disabled="healthLoading" @click="loadHealth">
            刷新
          </button>
        </div>
        <div v-if="health" class="stat-value" style="color: #16a34a">
          {{ health.status.toUpperCase() }}
        </div>
        <div v-else-if="healthError" class="stat-value" style="color: var(--danger)">异常</div>
        <div v-else class="stat-value muted">检测中...</div>
        <div class="muted" style="font-size: 0.8rem">
          <template v-if="health">
            版本 {{ health.version }} · 数据库 {{ health.dbType }} · {{ formatDateTime(health.timestamp) }}
          </template>
          <template v-else-if="healthError">{{ healthError }}</template>
        </div>
      </div>

      <div class="card stat-card">
        <span class="muted" style="font-size: 0.84rem">公共书源池（PUBLIC）</span>
        <div class="stat-value">{{ sourcesStore.publicSources.length }}</div>
        <div class="row" style="justify-content: space-between">
          <span class="muted" style="font-size: 0.8rem">
            已启用 {{ sourcesStore.publicSources.filter((s) => s.enabled).length }} 条
          </span>
          <RouterLink :to="{ path: '/sources', query: { tab: 'manage', scope: 'PUBLIC' } }" style="font-size: 0.8rem; color: var(--primary)">
            去管理 →
          </RouterLink>
        </div>
      </div>

      <div class="card stat-card">
        <span class="muted" style="font-size: 0.84rem">邀请码总数</span>
        <div class="stat-value">{{ invites.length }}</div>
        <span class="muted" style="font-size: 0.8rem">
          有效 {{ invites.filter((i) => !isExpired(i) && i.usedCount < i.maxUses).length }} 个
        </span>
      </div>
    </div>

    <!-- Generate invite -->
    <div class="card stack">
      <h2 style="margin: 0; font-size: 1.05rem">签发注册邀请码</h2>
      <form class="row" @submit.prevent="generateInvite">
        <label class="field-inline">
          <span>可用次数</span>
          <input v-model.number="maxUses" type="number" min="1" max="1000" style="width: 90px" />
        </label>
        <label class="field-inline">
          <span>有效期（小时）</span>
          <input v-model.number="ttlHours" type="number" min="1" max="8760" style="width: 100px" />
        </label>
        <button type="submit" :disabled="creating">
          {{ creating ? '生成中...' : '生成邀请码' }}
        </button>
      </form>
      <StatusBanner v-if="error" kind="error" :message="error" dismissible @dismiss="error = ''" />
      <StatusBanner v-if="notice" kind="success" :message="notice" dismissible @dismiss="notice = ''" />
    </div>

    <!-- Invites list -->
    <div class="card stack">
      <div class="row" style="justify-content: space-between">
        <h2 style="margin: 0; font-size: 1.05rem">邀请码列表</h2>
        <button type="button" class="btn-ghost btn-xs" :disabled="invitesLoading" @click="loadInvites">
          刷新列表
        </button>
      </div>

      <div v-if="invitesLoading" class="stack">
        <div class="skeleton-line" />
        <div class="skeleton-line" style="width: 80%" />
      </div>
      <p v-else-if="invites.length === 0" class="muted" style="margin: 0">暂无邀请码。</p>

      <div v-else class="invite-list">
        <div v-for="item in invites" :key="item.code" class="invite-row">
          <div class="stack" style="gap: 4px">
            <div class="row" style="gap: 8px">
              <code class="invite-code">{{ item.code }}</code>
              <span v-if="isExpired(item)" class="badge badge-danger">已过期</span>
              <span v-else-if="item.usedCount >= item.maxUses" class="badge">已用尽</span>
              <span v-else class="badge badge-public">可用</span>
            </div>
            <span class="muted" style="font-size: 0.8rem">
              已用 {{ item.usedCount }} / {{ item.maxUses }} · 过期时间：{{ formatDateTime(item.expiresAt) }}
            </span>
          </div>
          <div class="row" style="gap: 6px">
            <button type="button" class="btn-ghost btn-xs" @click="copyCode(item.code)">
              {{ copiedCode === item.code ? '已复制' : '复制' }}
            </button>
            <button
              type="button"
              class="btn-ghost btn-xs"
              style="color: var(--danger)"
              @click="revokeInvite(item.code)"
            >
              吊销
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- Diagnostics Card -->
    <div class="card stack">
      <div class="row" style="justify-content: space-between">
        <h2 style="margin: 0; font-size: 1.05rem">诊断监控（缓存 / 环境 / 书源健康）</h2>
        <button type="button" class="btn-ghost btn-xs" :disabled="diagLoading" @click="loadDiagnostics">
          刷新诊断
        </button>
      </div>

      <StatusBanner v-if="diagUnavailable" kind="warning" :message="diagUnavailable" />
      <StatusBanner v-if="diagError" kind="error" :message="diagError" dismissible @dismiss="diagError = ''" />

      <div v-if="diagLoading" class="stack">
        <div class="skeleton-line" />
        <div class="skeleton-line" style="width: 78%" />
      </div>

      <template v-else-if="diagnostics">
        <div class="stats-grid">
          <div class="state-chip">
            <span class="muted" style="font-size: 0.78rem">L1 内存缓存命中率</span>
            <strong style="font-size: 1.25rem">
              {{ formatHitRate(undefined, diagnostics.cache.l1HitCount, diagnostics.cache.l1MissCount) }}
            </strong>
            <span class="muted" style="font-size: 0.76rem">
              命中 {{ diagnostics.cache.l1HitCount }} / 未中 {{ diagnostics.cache.l1MissCount }} · 驱逐 {{ diagnostics.cache.l1EvictionCount }}
            </span>
            <span class="muted" style="font-size: 0.74rem">
              TOC L1：{{ formatHitRate(undefined, diagnostics.cache.tocL1HitCount, diagnostics.cache.tocL1MissCount) }}（{{ diagnostics.cache.tocL1HitCount }}/{{ diagnostics.cache.tocL1MissCount }}）
            </span>
          </div>
          <div class="state-chip">
            <span class="muted" style="font-size: 0.78rem">L2 落盘缓存命中率</span>
            <strong style="font-size: 1.25rem">
              {{ formatHitRate(undefined, diagnostics.cache.l2HitCount, diagnostics.cache.l2MissCount) }}
            </strong>
            <span class="muted" style="font-size: 0.76rem">
              条目 {{ diagnostics.cache.l2EntryCount }} · 占用 {{ formatSize(diagnostics.cache.l2TotalBytes) }}
            </span>
            <span class="muted" style="font-size: 0.74rem">
              命中 {{ diagnostics.cache.l2HitCount }} / 未中 {{ diagnostics.cache.l2MissCount }}
            </span>
          </div>
          <div class="state-chip">
            <span class="muted" style="font-size: 0.78rem">运行环境开关（activeEnv）</span>
            <div class="row" style="gap: 6px; margin-top: 2px">
              <span class="badge badge-public">DB: {{ diagnostics.activeEnv.dbType || 'unknown' }}</span>
              <span class="badge" :class="diagnostics.activeEnv.webviewEnabled ? 'badge-public' : ''">
                WebView: {{ diagnostics.activeEnv.webviewEnabled ? '启用' : '关闭' }}
              </span>
              <span class="badge" :class="diagnostics.activeEnv.encryptedStateEnabled ? 'badge-public' : 'badge-warn'">
                加密凭据: {{ diagnostics.activeEnv.encryptedStateEnabled ? '已配置' : '未配置' }}
              </span>
            </div>
          </div>
        </div>

        <div v-if="diagnostics.sources.length > 0" class="table-scroll">
          <table class="diag-table">
            <thead>
              <tr>
                <th>书源</th>
                <th>熔断状态</th>
                <th>健康度</th>
                <th>成功 / 失败 / 超时</th>
                <th>平均 / P95 延迟</th>
                <th>连续失败</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="src in diagnostics.sources" :key="src.sourceId">
                <td>{{ sourceLabelById(src.sourceId) }}</td>
                <td>
                  <span class="badge" :class="circuitBadgeClass(src.circuitState)">
                    {{ src.circuitState }}
                  </span>
                </td>
                <td :style="{ color: healthColor(src.healthScore), fontWeight: 600 }">
                  {{ src.healthScore.toFixed(0) }}
                </td>
                <td>{{ src.successCount }} / {{ src.failureCount }} / {{ src.timeoutCount }}</td>
                <td>{{ Math.round(src.avgLatencyMs) }} / {{ src.p95LatencyMs }} ms</td>
                <td>{{ src.failStreak }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else class="muted" style="margin: 0; font-size: 0.85rem">暂无书源健康统计记录。</p>
      </template>
    </div>

    <!-- API Keys Management -->
    <div class="card stack">
      <div class="row" style="justify-content: space-between">
        <div>
          <h2 style="margin: 0; font-size: 1.05rem">API Keys 管理</h2>
          <span class="muted" style="font-size: 0.8rem">明文密钥仅在创建瞬间展示一次，服务端仅保存哈希与前缀</span>
        </div>
        <button type="button" class="btn-ghost btn-xs" :disabled="keysLoading" @click="loadApiKeys">
          刷新列表
        </button>
      </div>

      <StatusBanner v-if="keysUnavailable" kind="warning" :message="keysUnavailable" />
      <StatusBanner v-if="keysError" kind="error" :message="keysError" dismissible @dismiss="keysError = ''" />
      <StatusBanner v-if="keysNotice" kind="success" :message="keysNotice" dismissible @dismiss="keysNotice = ''" />

      <div v-if="revealedPlaintextKey" class="key-reveal-box" role="alert">
        <div class="row" style="justify-content: space-between">
          <strong>请立即保存此 API Key（关闭后将无法再次查看）</strong>
          <button type="button" class="btn-ghost btn-xs" @click="dismissPlaintextKey">我已保存，隐藏</button>
        </div>
        <code class="key-reveal-value">{{ revealedPlaintextKey }}</code>
        <div class="row" style="justify-content: flex-end">
          <button type="button" class="btn-sm" @click="copyPlaintextKey">
            {{ copiedKey ? '已复制' : '复制密钥' }}
          </button>
        </div>
      </div>

      <form v-if="!keysUnavailable" class="stack" @submit.prevent="createApiKey">
        <div class="row">
          <input
            v-model="newKeyName"
            placeholder="密钥名称（如：浏览器扩展同步）"
            required
            style="flex: 1; min-width: 200px"
          />
          <select v-model.number="newKeyTtlDays" aria-label="有效期">
            <option :value="1">1 天</option>
            <option :value="7">7 天</option>
            <option :value="30">30 天</option>
            <option :value="90">90 天</option>
            <option :value="0">永不过期</option>
          </select>
          <button type="submit" :disabled="creatingKey || !newKeyName.trim()">
            {{ creatingKey ? '创建中...' : '创建 API Key' }}
          </button>
        </div>
        <div class="scopes-grid">
          <span class="muted" style="font-size: 0.82rem">权限范围：</span>
          <label v-for="scope in availableScopes" :key="scope" class="check-label" style="font-size: 0.84rem">
            <input
              type="checkbox"
              :checked="newKeyScopes.includes(scope)"
              @change="toggleKeyScope(scope)"
            />
            <code class="mono-code-track">{{ scope }}</code>
          </label>
        </div>
      </form>

      <div v-if="keysLoading" class="stack">
        <div class="skeleton-line" />
        <div class="skeleton-line" style="width: 75%" />
      </div>
      <p v-else-if="apiKeys.length === 0 && !keysUnavailable" class="muted" style="margin: 0">
        暂无 API Key。
      </p>
      <div v-else class="invite-list">
        <div v-for="keyItem in apiKeys" :key="keyItem.id" class="invite-row">
          <div class="stack" style="gap: 4px">
            <div class="row" style="gap: 8px">
              <strong>{{ keyItem.name }}</strong>
              <code class="invite-code">{{ keyItem.keyPrefix }}...</code>
              <span v-for="s in keyItem.scopes" :key="s" class="badge">{{ s }}</span>
              <span v-if="keyItem.revoked" class="badge badge-danger">已吊销</span>
            </div>
            <span class="muted" style="font-size: 0.8rem">
              最近使用：{{ keyItem.lastUsedAt ? formatDateTime(keyItem.lastUsedAt) : '从未使用' }} ·
              过期时间：{{ formatDateTime(keyItem.expiresAt ?? null) }}
            </span>
          </div>
          <button
            v-if="!keyItem.revoked"
            type="button"
            class="btn-ghost btn-xs"
            style="color: var(--danger)"
            @click="revokeApiKey(keyItem)"
          >
            吊销
          </button>
        </div>
      </div>
    </div>
  </section>
</template>
