import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { ApiError, api, type UserProfile } from '../api/client'
import { chapterCache } from '../services/chapterCache'
import { coverCache } from '../services/coverCache'
import { useBookshelfStore } from './bookshelf'
import { useSourcesStore } from './sources'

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

  function clearUserScopedState() {
    void chapterCache.clear()
    coverCache.clear()
    useBookshelfStore().reset()
    useSourcesStore().reset()
  }

  function setSession(newToken: string, profile: UserProfile) {
    const previousUserId = user.value?.id ?? null
    if (previousUserId !== null && previousUserId !== profile.id) {
      clearUserScopedState()
    }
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
    clearUserScopedState()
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
      if (user.value !== null && user.value.id !== profile.id) {
        clearUserScopedState()
      }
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
    setSession,
    login,
    register,
    logout,
    refreshMe,
  }
})
