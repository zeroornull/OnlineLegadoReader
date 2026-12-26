<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { useAuthStore } from './stores/auth'
import { useReaderPrefsStore } from './stores/readerPrefs'

const auth = useAuthStore()
const prefs = useReaderPrefsStore()
const router = useRouter()
const route = useRoute()

const isFullscreen = computed(() => Boolean(route.meta.fullscreen))
const isOffline = ref(typeof navigator !== 'undefined' ? !navigator.onLine : false)

function syncOnlineState() {
  isOffline.value = !navigator.onLine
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

onMounted(() => {
  void auth.refreshMe()
  window.addEventListener('online', syncOnlineState)
  window.addEventListener('offline', syncOnlineState)
})

onBeforeUnmount(() => {
  window.removeEventListener('online', syncOnlineState)
  window.removeEventListener('offline', syncOnlineState)
})
</script>

<template>
  <div class="app-shell" :class="{ 'app-shell-fullscreen': isFullscreen }">
    <div v-if="isOffline" class="offline-strip" role="status">
      当前处于离线状态，已缓存的章节仍可正常阅读
    </div>

    <header v-if="auth.isAuthenticated && !isFullscreen" class="topbar">
      <div class="topbar-inner">
        <RouterLink to="/bookshelf" class="brand">
          <span class="brand-mark" aria-hidden="true">读</span>
          <span>online-reader</span>
        </RouterLink>

        <nav class="nav desktop-nav" aria-label="主导航">
          <RouterLink to="/bookshelf">书架</RouterLink>
          <RouterLink to="/sources">搜索与书源</RouterLink>
          <RouterLink to="/local-upload">本地导入</RouterLink>
          <RouterLink to="/settings">个人设置</RouterLink>
          <RouterLink v-if="auth.isAdmin" to="/admin">管理后台</RouterLink>
        </nav>

        <div class="user-box">
          <button
            type="button"
            class="btn-ghost btn-xs"
            title="切换界面主题"
            @click="cycleUiTheme"
          >
            {{ uiThemeLabel }}
          </button>
          <span class="badge" :class="auth.isAdmin ? 'badge-public' : ''">
            {{ auth.user?.role }}
          </span>
          <span class="user-name">{{ auth.user?.username }}</span>
          <button type="button" class="btn-ghost btn-xs" @click="handleLogout">退出</button>
        </div>
      </div>
    </header>

    <main :class="isFullscreen ? 'main-fullscreen' : 'main-container'">
      <RouterView />
    </main>

    <!-- Mobile bottom navigation bar -->
    <nav
      v-if="auth.isAuthenticated && !isFullscreen"
      class="mobile-bottom-nav"
      aria-label="移动端导航"
    >
      <RouterLink to="/bookshelf" class="mobile-nav-item">
        <span>书架</span>
      </RouterLink>
      <RouterLink to="/sources" class="mobile-nav-item">
        <span>发现/源</span>
      </RouterLink>
      <RouterLink to="/local-upload" class="mobile-nav-item">
        <span>导入</span>
      </RouterLink>
      <RouterLink to="/settings" class="mobile-nav-item">
        <span>设置</span>
      </RouterLink>
      <RouterLink v-if="auth.isAdmin" to="/admin" class="mobile-nav-item">
        <span>管理</span>
      </RouterLink>
    </nav>
  </div>
</template>
