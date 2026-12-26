<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import {
  api,
  isOptionalEndpointError,
  type HealthResponse,
  type InviteCodeDto,
} from '../api/client'
import StatusBanner from '../components/StatusBanner.vue'
import { useSourcesStore } from '../stores/sources'
import { formatDateTime } from '../utils/format'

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
  void Promise.all([loadHealth(), loadInvites(), sourcesStore.load(true)])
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
  </section>
</template>
