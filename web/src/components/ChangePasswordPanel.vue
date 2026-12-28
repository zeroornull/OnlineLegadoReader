<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { api } from '../api/client'
import StatusBanner from './StatusBanner.vue'
import { useAuthStore } from '../stores/auth'
import {
  PASSWORD_MAX_LENGTH,
  PASSWORD_MIN_LENGTH,
  validateChangePassword,
} from '../utils/format'

const auth = useAuthStore()

const currentPassword = ref('')
const newPassword = ref('')
const confirmPassword = ref('')
const showCurrent = ref(false)
const showNew = ref(false)
const showConfirm = ref(false)
const submitting = ref(false)
const errorMessage = ref('')
const successMessage = ref('')

function resetPasswordFields() {
  currentPassword.value = ''
  newPassword.value = ''
  confirmPassword.value = ''
  showCurrent.value = false
  showNew.value = false
  showConfirm.value = false
}

async function submit() {
  if (submitting.value) return
  errorMessage.value = ''
  successMessage.value = ''

  const validationError = validateChangePassword(
    currentPassword.value,
    newPassword.value,
    confirmPassword.value,
  )
  if (validationError) {
    errorMessage.value = validationError
    return
  }

  submitting.value = true
  try {
    const res = await api.changePassword({
      currentPassword: currentPassword.value,
      newPassword: newPassword.value,
    })
    auth.setSession(res.token, res.user)
    resetPasswordFields()
    successMessage.value = '密码已修改，其他设备的旧登录态已失效'
  } catch (e) {
    errorMessage.value = e instanceof Error ? e.message : '修改密码失败'
  } finally {
    submitting.value = false
  }
}

onBeforeUnmount(() => {
  resetPasswordFields()
})
</script>

<template>
  <div class="card stack">
    <div>
      <h2 style="margin: 0; font-size: 1.05rem">修改密码</h2>
      <span class="muted" style="font-size: 0.8rem">
        修改后当前设备保持登录，其他设备的旧登录态将立即失效
      </span>
    </div>

    <StatusBanner
      v-if="errorMessage"
      kind="error"
      :message="errorMessage"
      dismissible
      @dismiss="errorMessage = ''"
    />
    <StatusBanner
      v-if="successMessage"
      kind="success"
      :message="successMessage"
      dismissible
      @dismiss="successMessage = ''"
    />

    <form class="stack" novalidate @submit.prevent="submit">
      <input
        type="text"
        name="username"
        :value="auth.user?.username ?? ''"
        autocomplete="username"
        readonly
        tabindex="-1"
        aria-hidden="true"
        class="sr-only-input"
      />

      <label class="field">
        <span class="field-label">当前密码</span>
        <div class="input-with-action">
          <input
            v-model="currentPassword"
            :type="showCurrent ? 'text' : 'password'"
            autocomplete="current-password"
            enterkeyhint="next"
            required
            placeholder="请输入当前密码"
            :disabled="submitting"
          />
          <button
            type="button"
            class="btn-ghost btn-xs password-toggle-btn"
            :aria-label="showCurrent ? '隐藏当前密码' : '显示当前密码'"
            :aria-pressed="showCurrent"
            :disabled="submitting"
            @click="showCurrent = !showCurrent"
          >
            {{ showCurrent ? '隐藏' : '显示' }}
          </button>
        </div>
      </label>

      <div class="password-form-grid">
        <label class="field">
          <span class="field-label">新密码</span>
          <div class="input-with-action">
            <input
              v-model="newPassword"
              :type="showNew ? 'text' : 'password'"
              autocomplete="new-password"
              enterkeyhint="next"
              required
              :minlength="PASSWORD_MIN_LENGTH"
              :maxlength="PASSWORD_MAX_LENGTH"
              :placeholder="`${PASSWORD_MIN_LENGTH}–${PASSWORD_MAX_LENGTH} 位字符`"
              :disabled="submitting"
            />
            <button
              type="button"
              class="btn-ghost btn-xs password-toggle-btn"
              :aria-label="showNew ? '隐藏新密码' : '显示新密码'"
              :aria-pressed="showNew"
              :disabled="submitting"
              @click="showNew = !showNew"
            >
              {{ showNew ? '隐藏' : '显示' }}
            </button>
          </div>
        </label>

        <label class="field">
          <span class="field-label">确认新密码</span>
          <div class="input-with-action">
            <input
              v-model="confirmPassword"
              :type="showConfirm ? 'text' : 'password'"
              autocomplete="new-password"
              enterkeyhint="done"
              required
              :minlength="PASSWORD_MIN_LENGTH"
              :maxlength="PASSWORD_MAX_LENGTH"
              placeholder="再次输入新密码"
              :disabled="submitting"
            />
            <button
              type="button"
              class="btn-ghost btn-xs password-toggle-btn"
              :aria-label="showConfirm ? '隐藏确认新密码' : '显示确认新密码'"
              :aria-pressed="showConfirm"
              :disabled="submitting"
              @click="showConfirm = !showConfirm"
            >
              {{ showConfirm ? '隐藏' : '显示' }}
            </button>
          </div>
        </label>
      </div>

      <div class="row form-submit-row" style="justify-content: flex-end">
        <button type="submit" class="form-submit-btn" :disabled="submitting">
          {{ submitting ? '修改中...' : '修改密码' }}
        </button>
      </div>
    </form>
  </div>
</template>
