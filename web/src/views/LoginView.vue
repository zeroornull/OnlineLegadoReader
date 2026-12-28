<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import StatusBanner from '../components/StatusBanner.vue'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const router = useRouter()
const route = useRoute()

const mode = ref<'login' | 'register'>('login')
const username = ref('')
const password = ref('')
const inviteCode = ref('')
const showPassword = ref(false)
const error = ref('')
const loading = ref(false)

function switchMode(next: 'login' | 'register') {
  mode.value = next
  error.value = ''
}

async function submit() {
  error.value = ''
  if (username.value.trim().length < 3) {
    error.value = '用户名长度至少为 3 个字符'
    return
  }
  if (password.value.length < 8) {
    error.value = '密码长度至少为 8 位'
    return
  }
  loading.value = true
  try {
    if (mode.value === 'login') {
      await auth.login(username.value, password.value)
    } else {
      await auth.register(username.value, password.value, inviteCode.value || undefined)
    }
    const rawRedirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/bookshelf'
    const safeRedirect =
      rawRedirect.startsWith('/') && !rawRedirect.startsWith('//') && !rawRedirect.startsWith('/\\')
        ? rawRedirect
        : '/bookshelf'
    await router.push(safeRedirect)
  } catch (e) {
    error.value = e instanceof Error ? e.message : '操作失败'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <section class="auth-page">
    <div class="card auth-card">
      <div class="auth-header">
        <div class="brand-mark brand-mark-lg" aria-hidden="true">读</div>
        <h1 class="auth-title">online-reader</h1>
        <p class="muted" style="margin: 0; font-size: 0.9rem">
          自托管多用户书源与本地 TXT / EPUB 阅读器
        </p>
      </div>

      <div class="segmented" role="tablist" aria-label="账号操作">
        <button
          type="button"
          role="tab"
          :aria-selected="mode === 'login'"
          :class="{ active: mode === 'login' }"
          @click="switchMode('login')"
        >
          登录
        </button>
        <button
          type="button"
          role="tab"
          :aria-selected="mode === 'register'"
          :class="{ active: mode === 'register' }"
          @click="switchMode('register')"
        >
          注册新账号
        </button>
      </div>

      <StatusBanner
        v-if="mode === 'register'"
        kind="info"
        message="首个注册用户将自动成为管理员（ADMIN）；后续注册需填写管理员签发的邀请码。"
      />

      <form class="stack" @submit.prevent="submit">
        <label class="field">
          <span class="field-label">用户名</span>
          <input
            v-model="username"
            required
            minlength="3"
            maxlength="32"
            autocomplete="username"
            autocapitalize="off"
            autocorrect="off"
            spellcheck="false"
            enterkeyhint="next"
            placeholder="3–32 位字符"
          />
        </label>

        <label class="field">
          <span class="field-label">密码</span>
          <div class="input-with-action">
            <input
              v-model="password"
              :type="showPassword ? 'text' : 'password'"
              required
              minlength="8"
              :autocomplete="mode === 'login' ? 'current-password' : 'new-password'"
              :enterkeyhint="mode === 'login' ? 'go' : 'next'"
              placeholder="至少 8 位"
            />
            <button
              type="button"
              class="btn-ghost btn-xs password-toggle-btn"
              @click="showPassword = !showPassword"
            >
              {{ showPassword ? '隐藏' : '显示' }}
            </button>
          </div>
        </label>

        <label v-if="mode === 'register'" class="field">
          <span class="field-label">邀请码（可选 / 首个管理员留空）</span>
          <input
            v-model="inviteCode"
            placeholder="请输入管理员签发的邀请码"
            autocomplete="off"
            autocapitalize="off"
            autocorrect="off"
            spellcheck="false"
            enterkeyhint="go"
          />
        </label>

        <StatusBanner v-if="error" kind="error" :message="error" />

        <button type="submit" :disabled="loading" class="auth-submit-btn">
          {{ loading ? '提交中...' : mode === 'login' ? '登录进入书架' : '创建账号' }}
        </button>
      </form>
    </div>
  </section>
</template>
