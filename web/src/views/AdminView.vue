<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type AdminDiagnosticsResponse,
  type HealthResponse,
  type InviteCodeDto,
} from '../api/client'
import ApiKeysPanel from '../components/ApiKeysPanel.vue'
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
  void Promise.all([loadHealth(), loadInvites(), loadDiagnostics(), sourcesStore.load(true)])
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
      <RouterLink :to="{ path: '/sources', query: { tab: 'manage', scope: 'PUBLIC' } }" class="admin-cta-link">
        <button type="button" class="form-submit-btn">管理公共书源池</button>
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
          <input v-model.number="maxUses" type="number" inputmode="numeric" min="1" max="1000" style="width: 90px" />
        </label>
        <label class="field-inline">
          <span>有效期（小时）</span>
          <input v-model.number="ttlHours" type="number" inputmode="numeric" min="1" max="8760" style="width: 100px" />
        </label>
        <button type="submit" class="form-submit-btn" :disabled="creating">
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
    <ApiKeysPanel />
  </section>
</template>
