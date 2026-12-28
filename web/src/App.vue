<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { useAuthStore } from './stores/auth'
import { useReaderPrefsStore } from './stores/readerPrefs'
import { resolveThemeColor, shouldShowMobileBottomNav } from './utils/mobile'

const auth = useAuthStore()
const prefs = useReaderPrefsStore()
const router = useRouter()
const route = useRoute()

const isFullscreen = computed(() => Boolean(route.meta.fullscreen))
const isLoginRoute = computed(() => route.name === 'login')
const showBottomNav = computed(() =>
  shouldShowMobileBottomNav(route.path, auth.isAuthenticated),
)
const isOffline = ref(typeof navigator !== 'undefined' ? !navigator.onLine : false)
const prefersDark = ref(
  typeof window !== 'undefined' && typeof window.matchMedia === 'function'
    ? window.matchMedia('(prefers-color-scheme: dark)').matches
    : false,
)

let colorSchemeMq: MediaQueryList | null = null

function syncOnlineState() {
  isOffline.value = !navigator.onLine
}

function handleColorSchemeChange(ev: MediaQueryListEvent) {
  prefersDark.value = ev.matches
}

function syncThemeColorMeta() {
  if (typeof document === 'undefined') return
  const color = resolveThemeColor({
    uiTheme: prefs.uiTheme,
    prefersDark: prefersDark.value,
    isReaderRoute: isFullscreen.value,
    readerBg: prefs.themeSpec.bg,
  })
  const existing = Array.from(document.querySelectorAll('meta[name="theme-color"]'))
  let target = existing[0] as HTMLMetaElement | undefined
  if (!target) {
    target = document.createElement('meta')
    target.setAttribute('name', 'theme-color')
    document.head.appendChild(target)
  }
  target.removeAttribute('media')
  target.setAttribute('content', color)
  for (let i = 1; i < existing.length; i += 1) {
    existing[i]?.remove()
  }
}

function cycleUiTheme() {
  const order = ['system', 'light', 'dark'] as const
  const next = order[(order.indexOf(prefs.uiTheme) + 1) % order.length]
  prefs.uiTheme = next
}

const uiThemeLabel = computed(() => {
  if (prefs.uiTheme === 'dark') return '深色'
  if (prefs.uiTheme === 'light') return '浅色'
  return '自动'
})

function handleLogout() {
  auth.logout()
  void router.push('/login')
}

watch(
  () => [prefs.uiTheme, prefs.themeSpec.bg, isFullscreen.value, prefersDark.value] as const,
  syncThemeColorMeta,
  { immediate: true },
)

onMounted(() => {
  void auth.refreshMe()
  window.addEventListener('online', syncOnlineState)
  window.addEventListener('offline', syncOnlineState)
  if (typeof window.matchMedia === 'function') {
    colorSchemeMq = window.matchMedia('(prefers-color-scheme: dark)')
    prefersDark.value = colorSchemeMq.matches
    if (typeof colorSchemeMq.addEventListener === 'function') {
      colorSchemeMq.addEventListener('change', handleColorSchemeChange)
    }
  }
  syncThemeColorMeta()
})

onBeforeUnmount(() => {
  window.removeEventListener('online', syncOnlineState)
  window.removeEventListener('offline', syncOnlineState)
  if (colorSchemeMq && typeof colorSchemeMq.removeEventListener === 'function') {
    colorSchemeMq.removeEventListener('change', handleColorSchemeChange)
  }
})
</script>

<template>
  <div
    class="app-shell"
    :class="{
      'app-shell-fullscreen': isFullscreen,
      'app-shell-auth': isLoginRoute,
      'app-shell-with-bottom-nav': showBottomNav,
    }"
  >
    <div v-if="isOffline" class="offline-strip" role="status">
      当前处于离线状态，已缓存的章节仍可正常阅读
    </div>

    <header v-if="auth.isAuthenticated && !isFullscreen" class="topbar">
      <div class="topbar-inner">
        <RouterLink to="/bookshelf" class="brand">
          <span class="brand-mark" aria-hidden="true">读</span>
          <span class="brand-text">online-reader</span>
        </RouterLink>

        <nav class="nav desktop-nav" aria-label="主导航">
          <RouterLink to="/bookshelf">书架</RouterLink>
          <RouterLink to="/sources">找书</RouterLink>
          <RouterLink to="/local-upload">本地导入</RouterLink>
          <RouterLink to="/settings">个人设置</RouterLink>
          <RouterLink v-if="auth.isAdmin" to="/admin">管理后台</RouterLink>
        </nav>

        <div class="user-box">
          <button
            type="button"
            class="btn-ghost btn-xs topbar-action-btn"
            :title="`切换界面主题（当前：${uiThemeLabel}）`"
            :aria-label="`切换界面主题，当前${uiThemeLabel}`"
            @click="cycleUiTheme"
          >
            {{ uiThemeLabel }}
          </button>
          <span class="badge user-role-badge" :class="auth.isAdmin ? 'badge-public' : ''">
            {{ auth.user?.role }}
          </span>
          <span class="user-name">{{ auth.user?.username }}</span>
          <button type="button" class="btn-ghost btn-xs topbar-action-btn" @click="handleLogout">
            退出
          </button>
        </div>
      </div>
    </header>

    <main
      :class="[
        isFullscreen ? 'main-fullscreen' : 'main-container',
        { 'main-container-auth': isLoginRoute },
      ]"
    >
      <RouterView />
    </main>

    <!-- Mobile bottom navigation bar (<= 640px, authenticated main views only) -->
    <nav
      v-if="showBottomNav"
      class="mobile-bottom-nav"
      aria-label="移动端导航"
    >
      <RouterLink to="/bookshelf" class="mobile-nav-item">
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20" />
          <path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2z" />
        </svg>
        <span>书架</span>
      </RouterLink>
      <RouterLink to="/sources" class="mobile-nav-item">
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <circle cx="11" cy="11" r="7" />
          <path d="m20 20-3.5-3.5" />
        </svg>
        <span>找书</span>
      </RouterLink>
      <RouterLink to="/local-upload" class="mobile-nav-item">
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" />
          <polyline points="17 8 12 3 7 8" />
          <line x1="12" y1="3" x2="12" y2="15" />
        </svg>
        <span>导入</span>
      </RouterLink>
      <RouterLink to="/settings" class="mobile-nav-item">
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <circle cx="12" cy="12" r="3" />
          <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.85 1 1.51 1H21a2 2 0 0 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
        </svg>
        <span>设置</span>
      </RouterLink>
      <RouterLink v-if="auth.isAdmin" to="/admin" class="mobile-nav-item">
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z" />
        </svg>
        <span>管理</span>
      </RouterLink>
    </nav>
  </div>
</template>
