import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { ApiError, api, type UserProfile } from '../api/client'

const TOKEN_KEY = 'or_token'
const USER_KEY = 'or_user'

function loadUser(): UserProfile | null {
  try {
    const raw = localStorage.getItem(USER_KEY)
    return raw ? (JSON.parse(raw) as UserProfile) : null
  } catch {
    return null
  }
}

export const useAuthStore = defineStore('auth', () => {
  const token = ref<string | null>(localStorage.getItem(TOKEN_KEY))
  const user = ref<UserProfile | null>(loadUser())
  const checking = ref(false)

  const isAuthenticated = computed(() => Boolean(token.value && user.value))
  const isAdmin = computed(() => user.value?.role === 'ADMIN')

  function setSession(newToken: string, profile: UserProfile) {
    token.value = newToken
    user.value = profile
    localStorage.setItem(TOKEN_KEY, newToken)
    localStorage.setItem(USER_KEY, JSON.stringify(profile))
  }

  function logout() {
    token.value = null
    user.value = null
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem(USER_KEY)
  }

  async function login(username: string, password: string) {
    const res = await api.login(username.trim(), password)
    setSession(res.token, res.user)
  }

  async function register(username: string, password: string, inviteCode?: string) {
    const res = await api.register(username.trim(), password, inviteCode)
    setSession(res.token, res.user)
  }

  async function refreshMe() {
    if (!token.value) return
    checking.value = true
    try {
      const profile = await api.me()
      user.value = profile
      localStorage.setItem(USER_KEY, JSON.stringify(profile))
    } catch (err) {
      // Only force logout on explicit 401; preserve session on transient network outage / offline PWA boot
      if (err instanceof ApiError && err.isUnauthorized) {
        logout()
      }
    } finally {
      checking.value = false
    }
  }

  return {
    token,
    user,
    checking,
    isAuthenticated,
    isAdmin,
    login,
    register,
    logout,
    refreshMe,
  }
})
