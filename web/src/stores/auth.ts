import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { api, type UserProfile } from '../api/client'

export const useAuthStore = defineStore('auth', () => {
  const token = ref<string | null>(localStorage.getItem('or_token'))
  const user = ref<UserProfile | null>(loadUser())

  const isAuthenticated = computed(() => Boolean(token.value && user.value))
  const isAdmin = computed(() => user.value?.role === 'ADMIN')

  function setSession(newToken: string, profile: UserProfile) {
    token.value = newToken
    user.value = profile
    localStorage.setItem('or_token', newToken)
    localStorage.setItem('or_user', JSON.stringify(profile))
  }

  function logout() {
    token.value = null
    user.value = null
    localStorage.removeItem('or_token')
    localStorage.removeItem('or_user')
  }

  async function login(username: string, password: string) {
    const res = await api.login(username, password)
    setSession(res.token, res.user)
  }

  async function register(username: string, password: string, inviteCode?: string) {
    const res = await api.register(username, password, inviteCode)
    setSession(res.token, res.user)
  }

  async function refreshMe() {
    if (!token.value) return
    try {
      const profile = await api.me()
      user.value = profile
      localStorage.setItem('or_user', JSON.stringify(profile))
    } catch {
      logout()
    }
  }

  return {
    token,
    user,
    isAuthenticated,
    isAdmin,
    login,
    register,
    logout,
    refreshMe,
  }
})

function loadUser(): UserProfile | null {
  try {
    const raw = localStorage.getItem('or_user')
    return raw ? (JSON.parse(raw) as UserProfile) : null
  } catch {
    return null
  }
}
