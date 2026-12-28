<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type BookSourceDto,
  type UserSourceStateDto,
} from '../api/client'
import { useScrollLock } from '../composables/useScrollLock'
import { formatDateTime } from '../utils/format'
import StatusBanner from './StatusBanner.vue'

const props = defineProps<{
  source: BookSourceDto | null
}>()

const emit = defineEmits<{
  close: []
}>()

const loading = ref(false)
useScrollLock(computed(() => Boolean(props.source)))
const saving = ref(false)
const clearing = ref(false)
const unavailableMessage = ref('')
const error = ref('')
const notice = ref('')
const stateMeta = ref<UserSourceStateDto | null>(null)

// Sensitive inputs are cleared immediately after save and never repopulated from server
const cookiesInput = ref('')
const loginHeaderInput = ref('')
const variablesInput = ref('')
const clearCookies = ref(false)
const clearLoginHeader = ref(false)

function resetInputs() {
  cookiesInput.value = ''
  loginHeaderInput.value = ''
  variablesInput.value = ''
  clearCookies.value = false
  clearLoginHeader.value = false
}

async function loadState() {
  if (!props.source) return
  loading.value = true
  error.value = ''
  notice.value = ''
  unavailableMessage.value = ''
  stateMeta.value = null
  try {
    stateMeta.value = await api.getSourceState(props.source.id)
  } catch (e) {
    if (isServiceUnavailableError(e)) {
      unavailableMessage.value =
        '服务端未配置 SOURCE_STATE_ENC_KEY，暂无法读写加密书源凭据与 Cookie 状态。'
    } else if (isOptionalEndpointError(e)) {
      unavailableMessage.value =
        '后端尚未启用加密凭据接口（/api/sources/{id}/state）。'
    } else {
      error.value = e instanceof Error ? e.message : '加载凭据状态失败'
    }
  } finally {
    loading.value = false
  }
}

async function saveState() {
  if (!props.source || saving.value) return
  error.value = ''
  notice.value = ''
  unavailableMessage.value = ''

  let parsedVars: Record<string, string> | undefined
  if (variablesInput.value.trim()) {
    try {
      const obj = JSON.parse(variablesInput.value) as unknown
      if (!obj || typeof obj !== 'object' || Array.isArray(obj)) {
        error.value = '变量必须是 JSON 对象（键值对）'
        return
      }
      parsedVars = {}
      for (const [k, v] of Object.entries(obj as Record<string, unknown>)) {
        parsedVars[k] = String(v ?? '')
      }
    } catch {
      error.value = '变量 JSON 解析失败，请输入如 {"token":"xxx"} 的对象'
      return
    }
  }

  const payload = {
    cookies: clearCookies.value ? '' : (cookiesInput.value.trim() || undefined),
    loginHeader: clearLoginHeader.value ? '' : (loginHeaderInput.value.trim() || undefined),
    variables: parsedVars,
  }

  if (
    payload.cookies === undefined &&
    payload.loginHeader === undefined &&
    payload.variables === undefined
  ) {
    error.value = '请至少填写一项要更新的凭据或勾选清除项'
    return
  }

  saving.value = true
  try {
    stateMeta.value = await api.updateSourceState(props.source.id, payload)
    resetInputs()
    notice.value = '凭据已加密保存（为保护隐私，明文不会再次回显）。'
  } catch (e) {
    if (isServiceUnavailableError(e)) {
      unavailableMessage.value =
        '服务端未配置 SOURCE_STATE_ENC_KEY，暂无法保存加密凭据。'
    } else if (isOptionalEndpointError(e)) {
      unavailableMessage.value =
        '后端尚未启用加密凭据接口（PUT /api/sources/{id}/state）。'
    } else {
      error.value = e instanceof Error ? e.message : '保存凭据失败'
    }
  } finally {
    saving.value = false
  }
}

async function deleteAllState() {
  if (!props.source || clearing.value) return
  error.value = ''
  notice.value = ''
  clearing.value = true
  try {
    await api.deleteSourceState(props.source.id)
    resetInputs()
    stateMeta.value = {
      sourceId: props.source.id,
      configured: false,
      hasCookies: false,
      hasLoginHeader: false,
      cookieKeys: [],
      variableKeys: [],
      updatedAt: null,
    }
    notice.value = '已清除当前账号在该书源上的全部加密凭据与变量。'
  } catch (e) {
    if (isServiceUnavailableError(e)) {
      unavailableMessage.value =
        '服务端未配置 SOURCE_STATE_ENC_KEY，暂无法清除加密凭据。'
    } else if (isOptionalEndpointError(e)) {
      unavailableMessage.value =
        '后端尚未启用加密凭据接口（DELETE /api/sources/{id}/state）。'
    } else {
      error.value = e instanceof Error ? e.message : '清除凭据失败'
    }
  } finally {
    clearing.value = false
  }
}

function handleKeydown(ev: KeyboardEvent) {
  if (props.source && ev.key === 'Escape') {
    ev.stopPropagation()
    emit('close')
  }
}

watch(
  () => props.source?.id,
  (id) => {
    resetInputs()
    if (id) void loadState()
  },
  { immediate: true },
)

onMounted(() => window.addEventListener('keydown', handleKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', handleKeydown))
</script>

<template>
  <Teleport to="body">
    <div v-if="source" class="modal-backdrop" @click.self="emit('close')">
      <div
        class="card modal-card modal-wide stack"
        role="dialog"
        aria-modal="true"
        aria-label="书源加密凭据状态"
      >
        <div class="row" style="justify-content: space-between; flex-wrap: nowrap">
          <div style="min-width: 0">
            <h3 class="ellipsis" style="margin: 0">凭据 / Cookie 加密状态</h3>
            <span class="muted ellipsis" style="font-size: 0.8rem; display: block">
              {{ source.name }} · 仅对当前登录账号生效，保存后明文不可回显
            </span>
          </div>
          <button type="button" class="btn-icon" aria-label="关闭" @click="emit('close')">×</button>
        </div>

        <StatusBanner v-if="unavailableMessage" kind="warning" :message="unavailableMessage" />
        <StatusBanner v-if="error" kind="error" :message="error" dismissible @dismiss="error = ''" />
        <StatusBanner v-if="notice" kind="success" :message="notice" dismissible @dismiss="notice = ''" />

        <div v-if="loading" class="stack">
          <div class="skeleton-line" />
          <div class="skeleton-line" style="width: 72%" />
        </div>

        <template v-else-if="stateMeta">
          <div class="state-summary-grid">
            <div class="state-chip">
              <span class="muted" style="font-size: 0.76rem">Cookies</span>
              <span class="badge" :class="stateMeta.hasCookies ? 'badge-public' : ''">
                {{ stateMeta.hasCookies ? '已加密配置' : '未设置' }}
              </span>
              <div v-if="stateMeta.cookieKeys && stateMeta.cookieKeys.length > 0" class="row" style="gap: 4px">
                <code v-for="k in stateMeta.cookieKeys" :key="k" class="badge">{{ k }}</code>
              </div>
            </div>
            <div class="state-chip">
              <span class="muted" style="font-size: 0.76rem">Login Header</span>
              <span class="badge" :class="stateMeta.hasLoginHeader ? 'badge-public' : ''">
                {{ stateMeta.hasLoginHeader ? '已加密配置' : '未设置' }}
              </span>
            </div>
            <div class="state-chip">
              <span class="muted" style="font-size: 0.76rem">变量键名</span>
              <span v-if="stateMeta.variableKeys.length === 0" class="muted" style="font-size: 0.82rem">无</span>
              <div v-else class="row" style="gap: 4px">
                <code v-for="k in stateMeta.variableKeys" :key="k" class="badge">{{ k }}</code>
              </div>
            </div>
          </div>
          <div v-if="stateMeta.updatedAt" class="muted" style="font-size: 0.78rem">
            最近更新：{{ formatDateTime(stateMeta.updatedAt) }}
          </div>
        </template>

        <form v-if="!unavailableMessage" class="stack" autocomplete="off" @submit.prevent="saveState">
          <label class="field">
            <span class="field-label">Cookies（留空则保持不变）</span>
            <textarea
              v-model="cookiesInput"
              rows="3"
              autocomplete="off"
              spellcheck="false"
              placeholder="name=value; session=..."
              class="mono-input"
            />
            <label class="check-label muted" style="font-size: 0.8rem">
              <input v-model="clearCookies" type="checkbox" />
              <span>同时清除已有 Cookies</span>
            </label>
          </label>

          <label class="field">
            <span class="field-label">Login Header（JSON 或 Header 串，留空保持不变）</span>
            <textarea
              v-model="loginHeaderInput"
              rows="2"
              autocomplete="off"
              spellcheck="false"
              placeholder='{"Authorization":"Bearer ..."}'
              class="mono-input"
            />
            <label class="check-label muted" style="font-size: 0.8rem">
              <input v-model="clearLoginHeader" type="checkbox" />
              <span>同时清除已有 Login Header</span>
            </label>
          </label>

          <label class="field">
            <span class="field-label">书源变量（JSON 对象，可选）</span>
            <textarea
              v-model="variablesInput"
              rows="2"
              autocomplete="off"
              spellcheck="false"
              placeholder='{"siteToken":"..."}'
              class="mono-input"
            />
            <span class="muted" style="font-size: 0.78rem">
              留空则保持已有变量不变；提交 <code>{}</code> 可清空已保存的变量。
            </span>
          </label>

          <div class="row" style="justify-content: space-between">
            <button
              type="button"
              class="btn-danger btn-sm"
              :disabled="clearing || saving"
              @click="deleteAllState"
            >
              {{ clearing ? '清除中...' : '清空全部凭据' }}
            </button>
            <div class="row" style="gap: 8px">
              <button type="button" class="btn-ghost" @click="emit('close')">关闭</button>
              <button type="submit" :disabled="saving || clearing">
                {{ saving ? '加密保存中...' : '加密保存' }}
              </button>
            </div>
          </div>
        </form>
        <div v-else class="row" style="justify-content: flex-end">
          <button type="button" class="btn-ghost" @click="emit('close')">关闭</button>
        </div>
      </div>
    </div>
  </Teleport>
</template>
