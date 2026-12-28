<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type SourceScope,
  type SourceSubscriptionDto,
  type SubscriptionSyncResult,
} from '../api/client'
import { useAuthStore } from '../stores/auth'
import { useSourcesStore } from '../stores/sources'
import { formatDateTime, formatNextSyncLabel } from '../utils/format'
import StatusBanner from './StatusBanner.vue'

const auth = useAuthStore()
const sourcesStore = useSourcesStore()

const subscriptions = ref<SourceSubscriptionDto[]>([])
const loading = ref(true)
const unavailable = ref('')
const error = ref('')
const notice = ref('')

const newName = ref('')
const newUrl = ref('')
const newScope = ref<SourceScope>('PRIVATE')
const creating = ref(false)

const syncingId = ref<number | null>(null)
const lastSyncMap = ref<Record<number, SubscriptionSyncResult>>({})

// Inline edit state
const editingId = ref<number | null>(null)
const editName = ref('')
const editUrl = ref('')
const editInterval = ref(0)
const editError = ref('')
const savingEdit = ref(false)

async function loadSubscriptions() {
  loading.value = true
  error.value = ''
  unavailable.value = ''
  try {
    subscriptions.value = await api.listSubscriptions()
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      unavailable.value = '后端尚未启用书源订阅接口（/api/subscriptions）。'
    } else {
      error.value = e instanceof Error ? e.message : '加载订阅列表失败'
    }
  } finally {
    loading.value = false
  }
}

async function addSubscription() {
  const url = newUrl.value.trim()
  if (!url) return
  if (!/^https?:\/\//i.test(url)) {
    error.value = '订阅 URL 必须以 http:// 或 https:// 开头'
    return
  }
  creating.value = true
  error.value = ''
  notice.value = ''
  try {
    const scope: SourceScope = newScope.value === 'PUBLIC' && !auth.isAdmin ? 'PRIVATE' : newScope.value
    let fallbackName = '书源订阅'
    try {
      fallbackName = new URL(url).hostname || fallbackName
    } catch {
      // keep default
    }
    const created = await api.createSubscription({
      name: newName.value.trim() || fallbackName,
      subscriptionUrl: url,
      scope,
      enabled: true,
    })
    subscriptions.value = [created, ...subscriptions.value]
    newName.value = ''
    newUrl.value = ''
    notice.value = `已添加书源订阅「${created.name || created.subscriptionUrl}」`
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      unavailable.value = '后端尚未启用书源订阅创建接口（POST /api/subscriptions）。'
    } else {
      error.value = e instanceof Error ? e.message : '添加订阅失败'
    }
  } finally {
    creating.value = false
  }
}

function startEdit(sub: SourceSubscriptionDto) {
  editingId.value = sub.id
  editName.value = sub.name
  editUrl.value = sub.subscriptionUrl
  editInterval.value = sub.syncIntervalMinutes ?? 0
  editError.value = ''
}

function cancelEdit() {
  editingId.value = null
  editError.value = ''
}

async function saveEdit(sub: SourceSubscriptionDto) {
  const name = editName.value.trim()
  const url = editUrl.value.trim()
  const rawInterval = Number(editInterval.value)

  if (!name) {
    editError.value = '订阅名称不能为空'
    return
  }
  if (!/^https?:\/\//i.test(url)) {
    editError.value = '订阅 URL 必须以 http:// 或 https:// 开头'
    return
  }
  if (!Number.isFinite(rawInterval) || rawInterval < 0) {
    editError.value = '同步间隔必须为不小于 0 的整数（0 表示仅手动）'
    return
  }

  const syncIntervalMinutes = Math.trunc(rawInterval)
  savingEdit.value = true
  editError.value = ''
  error.value = ''
  notice.value = ''
  try {
    const updated = await api.updateSubscription(sub.id, {
      name,
      subscriptionUrl: url,
      syncIntervalMinutes,
    })
    const idx = subscriptions.value.findIndex((s) => s.id === sub.id)
    if (idx >= 0) subscriptions.value[idx] = updated
    editingId.value = null
    notice.value = `已更新订阅「${updated.name || updated.subscriptionUrl}」`
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      editError.value = '后端尚未启用订阅编辑接口（PATCH /api/subscriptions/{id}）。'
    } else {
      editError.value = e instanceof Error ? e.message : '保存订阅失败'
    }
  } finally {
    savingEdit.value = false
  }
}

async function toggleEnabled(sub: SourceSubscriptionDto) {
  error.value = ''
  notice.value = ''
  try {
    const updated = await api.updateSubscription(sub.id, { enabled: !sub.enabled })
    const idx = subscriptions.value.findIndex((s) => s.id === sub.id)
    if (idx >= 0) subscriptions.value[idx] = updated
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      notice.value = '后端尚未启用订阅启停更新接口（PATCH /api/subscriptions/{id}）。'
    } else {
      error.value = e instanceof Error ? e.message : '更新订阅状态失败'
    }
  }
}

async function syncNow(sub: SourceSubscriptionDto) {
  syncingId.value = sub.id
  error.value = ''
  notice.value = ''
  try {
    const res = await api.syncSubscription(sub.id)
    lastSyncMap.value = { ...lastSyncMap.value, [sub.id]: res }
    notice.value = `订阅「${sub.name || sub.subscriptionUrl}」同步完成：新增 ${res.added}，更新 ${res.updated}，未变 ${res.unchanged}，池内未包含 ${res.removedCandidates}（不会自动删除），无效 ${res.invalidCount}`
    await Promise.all([loadSubscriptions(), sourcesStore.load(true)])
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      notice.value = '后端尚未启用订阅同步接口（POST /api/subscriptions/{id}/sync）。'
    } else {
      error.value = e instanceof Error ? e.message : '订阅同步失败'
    }
  } finally {
    syncingId.value = null
  }
}

async function removeSubscription(sub: SourceSubscriptionDto) {
  error.value = ''
  notice.value = ''
  try {
    await api.deleteSubscription(sub.id)
    if (editingId.value === sub.id) cancelEdit()
    subscriptions.value = subscriptions.value.filter((s) => s.id !== sub.id)
    notice.value = `已删除订阅「${sub.name || sub.subscriptionUrl}」`
  } catch (e) {
    error.value = e instanceof Error ? e.message : '删除订阅失败'
  }
}

function nextSyncLabel(sub: SourceSubscriptionDto): string {
  return formatNextSyncLabel(sub.lastSyncedAt, sub.syncIntervalMinutes, sub.enabled)
}

function nextSyncBadgeClass(sub: SourceSubscriptionDto): string {
  const label = nextSyncLabel(sub)
  if (label === '待同步') return 'badge-warn'
  if (label === '已停用' || label === '手动') return 'badge-muted'
  return 'badge-ok'
}

function canManage(sub: SourceSubscriptionDto): boolean {
  return sub.scope === 'PRIVATE' || auth.isAdmin
}

function handleEscape(ev: KeyboardEvent) {
  if (ev.key === 'Escape' && editingId.value !== null && !savingEdit.value) {
    cancelEdit()
  }
}

onMounted(() => {
  window.addEventListener('keydown', handleEscape)
  void loadSubscriptions()
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleEscape)
})
</script>

<template>
  <div class="stack">
    <div class="card stack">
      <div class="row" style="justify-content: space-between">
        <h2 style="margin: 0; font-size: 1.05rem">添加书源订阅</h2>
        <button type="button" class="btn-ghost btn-xs" :disabled="loading" @click="loadSubscriptions">
          刷新列表
        </button>
      </div>
      <form class="row sub-create-form" @submit.prevent="addSubscription">
        <input v-model="newName" placeholder="订阅名称（可选）" class="sub-name-input" />
        <input
          v-model="newUrl"
          type="url"
          inputmode="url"
          autocapitalize="off"
          autocorrect="off"
          spellcheck="false"
          enterkeyhint="done"
          required
          placeholder="https://example.com/sources.json"
          class="sub-url-input"
        />
        <select v-model="newScope" aria-label="订阅范围" class="sub-scope-select">
          <option value="PRIVATE">PRIVATE 私有</option>
          <option v-if="auth.isAdmin" value="PUBLIC">PUBLIC 公共</option>
        </select>
        <button type="submit" class="form-submit-btn" :disabled="creating || !newUrl.trim()">
          {{ creating ? '添加中...' : '添加订阅' }}
        </button>
      </form>
      <StatusBanner v-if="unavailable" kind="warning" :message="unavailable" />
      <StatusBanner v-if="error" kind="error" :message="error" dismissible @dismiss="error = ''" />
      <StatusBanner v-if="notice" kind="success" :message="notice" dismissible @dismiss="notice = ''" />
    </div>

    <div v-if="loading" class="card stack">
      <div class="skeleton-line" />
      <div class="skeleton-line" style="width: 72%" />
    </div>

    <div v-else-if="subscriptions.length === 0 && !unavailable" class="card empty-state">
      <h3 style="margin: 0 0 6px">暂无书源订阅</h3>
      <p class="muted" style="margin: 0">
        添加合法的 Legado 3.0 书源订阅 URL 后，可一键增量同步并查看新增/更新/无效统计。
      </p>
    </div>

    <div v-else class="stack">
      <article v-for="sub in subscriptions" :key="sub.id" class="card source-card">
        <div class="source-main">
          <div class="row" style="gap: 8px">
            <strong>{{ sub.name || '未命名订阅' }}</strong>
            <span class="badge" :class="sub.scope === 'PUBLIC' ? 'badge-public' : 'badge-private'">
              {{ sub.scope }}
            </span>
            <span v-if="!sub.enabled" class="badge badge-warn">已停用</span>
            <span class="badge" :class="nextSyncBadgeClass(sub)">
              下次同步：{{ nextSyncLabel(sub) }}
            </span>
            <span v-if="sub.lastAddedCount || sub.lastUpdatedCount" class="badge">
              上次 +{{ sub.lastAddedCount ?? 0 }} / ~{{ sub.lastUpdatedCount ?? 0 }}
            </span>
          </div>
          <div class="muted ellipsis" style="font-size: 0.84rem">{{ sub.subscriptionUrl }}</div>
          <div class="muted" style="font-size: 0.78rem">
            最近同步：{{ sub.lastSyncedAt ? formatDateTime(sub.lastSyncedAt) : '从未同步' }}
            <template v-if="sub.lastStatus"> · {{ sub.lastStatus }}</template>
            <template v-if="sub.syncIntervalMinutes > 0"> · 间隔 {{ sub.syncIntervalMinutes }} 分钟</template>
            <template v-else> · 仅手动同步</template>
          </div>
          <div v-if="sub.lastError" style="font-size: 0.78rem; color: var(--danger)">
            错误：{{ sub.lastError }}
          </div>
          <div v-if="lastSyncMap[sub.id]" class="sync-stats-row">
            <span class="badge badge-public">新增 {{ lastSyncMap[sub.id]!.added }}</span>
            <span class="badge">更新 {{ lastSyncMap[sub.id]!.updated }}</span>
            <span class="badge">未变 {{ lastSyncMap[sub.id]!.unchanged }}</span>
            <span class="badge badge-warn" title="与当前源池的差异计数，不会自动删除">池内未包含 {{ lastSyncMap[sub.id]!.removedCandidates }}</span>
            <span class="badge" :class="lastSyncMap[sub.id]!.invalidCount > 0 ? 'badge-danger' : ''">
              无效 {{ lastSyncMap[sub.id]!.invalidCount }}
            </span>
          </div>
        </div>

        <div v-if="canManage(sub)" class="row source-card-actions" style="gap: 6px">
          <button
            type="button"
            class="btn-sm"
            :disabled="syncingId === sub.id"
            @click="syncNow(sub)"
          >
            {{ syncingId === sub.id ? '同步中...' : '立即同步' }}
          </button>
          <button
            type="button"
            class="btn-ghost btn-xs"
            @click="editingId === sub.id ? cancelEdit() : startEdit(sub)"
          >
            {{ editingId === sub.id ? '收起' : '编辑' }}
          </button>
          <button type="button" class="btn-ghost btn-xs" @click="toggleEnabled(sub)">
            {{ sub.enabled ? '停用' : '启用' }}
          </button>
          <button type="button" class="btn-danger btn-xs" @click="removeSubscription(sub)">
            删除
          </button>
        </div>

        <form
          v-if="editingId === sub.id && canManage(sub)"
          class="sub-edit-form stack"
          @submit.prevent="saveEdit(sub)"
        >
          <div class="row">
            <label class="field sub-edit-field">
              <span class="field-label">订阅名称</span>
              <input v-model="editName" type="text" required maxlength="100" placeholder="订阅名称" />
            </label>
            <label class="field sub-edit-field sub-edit-field-wide">
              <span class="field-label">订阅 URL</span>
              <input v-model="editUrl" type="url" inputmode="url" autocapitalize="off" autocorrect="off" spellcheck="false" required placeholder="https://example.com/sources.json" />
            </label>
            <label class="field sub-edit-field-sm">
              <span class="field-label">同步间隔（分钟，0=手动）</span>
              <input v-model.number="editInterval" type="number" inputmode="numeric" min="0" step="1" />
            </label>
          </div>
          <StatusBanner v-if="editError" kind="error" :message="editError" />
          <div class="row" style="justify-content: flex-end">
            <button type="button" class="btn-ghost btn-xs" :disabled="savingEdit" @click="cancelEdit">
              取消
            </button>
            <button type="submit" class="btn-sm" :disabled="savingEdit">
              {{ savingEdit ? '保存中...' : '保存修改' }}
            </button>
          </div>
        </form>
      </article>
    </div>
  </div>
</template>
