<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type ApiKeyDto,
} from '../api/client'
import StatusBanner from './StatusBanner.vue'
import { formatDateTime } from '../utils/format'

withDefaults(
  defineProps<{
    title?: string
    subtitle?: string
  }>(),
  {
    title: 'API Keys 管理',
    subtitle: '明文密钥仅在创建瞬间展示一次，服务端仅保存哈希与前缀',
  },
)

// Exact aligned scopes matching server ALLOWED_API_KEY_SCOPES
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
let copyResetTimer: ReturnType<typeof setTimeout> | null = null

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
    if (copyResetTimer) clearTimeout(copyResetTimer)
    copyResetTimer = setTimeout(() => {
      copiedKey.value = false
      copyResetTimer = null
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

onMounted(() => {
  void loadApiKeys()
})

onBeforeUnmount(() => {
  if (copyResetTimer) clearTimeout(copyResetTimer)
  revealedPlaintextKey.value = ''
})
</script>

<template>
  <div class="card stack">
    <div class="row" style="justify-content: space-between">
      <div>
        <h2 style="margin: 0; font-size: 1.05rem">{{ title }}</h2>
        <span class="muted" style="font-size: 0.8rem">{{ subtitle }}</span>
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
      <div class="row api-key-form-row">
        <input
          v-model="newKeyName"
          placeholder="密钥名称（如：浏览器扩展同步）"
          required
          enterkeyhint="done"
          class="api-key-name-input"
        />
        <select v-model.number="newKeyTtlDays" aria-label="有效期" class="api-key-ttl-select">
          <option :value="1">1 天</option>
          <option :value="7">7 天</option>
          <option :value="30">30 天</option>
          <option :value="90">90 天</option>
          <option :value="0">永不过期</option>
        </select>
        <button type="submit" class="form-submit-btn" :disabled="creatingKey || !newKeyName.trim()">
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
        <div class="stack" style="gap: 4px; min-width: 0; flex: 1">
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
</template>
