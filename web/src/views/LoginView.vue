<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const router = useRouter()
const route = useRoute()

const mode = ref<'login' | 'register'>('login')
const username = ref('')
const password = ref('')
const inviteCode = ref('')
const error = ref('')
const loading = ref(false)

async function submit() {
  error.value = ''
  loading.value = true
  try {
    if (mode.value === 'login') {
      await auth.login(username.value, password.value)
    } else {
      await auth.register(username.value, password.value, inviteCode.value || undefined)
    }
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/bookshelf'
    await router.push(redirect)
  } catch (e) {
    error.value = e instanceof Error ? e.message : '操作失败'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="card" style="max-width: 420px; margin: 48px auto">
    <h2>{{ mode === 'login' ? '登录 online-reader' : '注册账号' }}</h2>
    <p class="muted">
      首个注册用户将自动成为管理员（ADMIN）；后续注册需填写管理员签发的邀请码。
    </p>

    <form class="stack" @submit.prevent="submit">
      <label class="stack">
        <span>用户名</span>
        <input v-model="username" required minlength="3" maxlength="32" autocomplete="username" />
      </label>

      <label class="stack">
        <span>密码</span>
        <input v-model="password" type="password" required minlength="8" autocomplete="current-password" />
      </label>

      <label v-if="mode === 'register'" class="stack">
        <span>邀请码（首个管理员可留空）</span>
        <input v-model="inviteCode" placeholder="可选 / 管理员签发" />
      </label>

      <p v-if="error" class="error">{{ error }}</p>

      <button type="submit" :disabled="loading">
        {{ loading ? '处理中...' : mode === 'login' ? '登录' : '注册' }}
      </button>
    </form>

    <div style="margin-top: 14px">
      <button
        type="button"
        class="btn-ghost"
        @click="mode = mode === 'login' ? 'register' : 'login'"
      >
        {{ mode === 'login' ? '还没有账号？去注册' : '已有账号？返回登录' }}
      </button>
    </div>
  </div>
</template>
