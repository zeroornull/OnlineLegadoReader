<script setup lang="ts">
import { onMounted } from 'vue'
import { RouterLink, RouterView, useRouter } from 'vue-router'
import { useAuthStore } from './stores/auth'

const auth = useAuthStore()
const router = useRouter()

onMounted(() => {
  void auth.refreshMe()
})

function handleLogout() {
  auth.logout()
  void router.push('/login')
}
</script>

<template>
  <div class="app-shell">
    <header v-if="auth.isAuthenticated" class="topbar">
      <div class="brand">online-reader</div>
      <nav class="nav">
        <RouterLink to="/bookshelf">书架</RouterLink>
        <RouterLink to="/sources">搜索与书源</RouterLink>
        <RouterLink to="/local-upload">本地导入</RouterLink>
        <RouterLink v-if="auth.isAdmin" to="/admin">管理后台</RouterLink>
      </nav>
      <div class="user-box">
        <span class="badge">{{ auth.user?.role }}</span>
        <span>{{ auth.user?.username }}</span>
        <button class="btn-ghost" @click="handleLogout">退出</button>
      </div>
    </header>

    <main class="main-container">
      <RouterView />
    </main>
  </div>
</template>
