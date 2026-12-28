<script setup lang="ts">
import { onMounted, ref } from 'vue'
import ApiKeysPanel from '../components/ApiKeysPanel.vue'
import ChangePasswordPanel from '../components/ChangePasswordPanel.vue'
import ReadingStatsPanel from '../components/ReadingStatsPanel.vue'
import StatusBanner from '../components/StatusBanner.vue'
import { chapterCache, type CacheStats } from '../services/chapterCache'
import { coverCache } from '../services/coverCache'
import { useAuthStore } from '../stores/auth'
import { formatSize } from '../utils/format'

const auth = useAuthStore()

const cacheStats = ref<CacheStats | null>(null)
const coverCount = ref(0)
const cacheLoading = ref(true)
const clearing = ref(false)
const cacheNotice = ref('')

async function refreshCacheStats() {
  cacheLoading.value = true
  try {
    cacheStats.value = await chapterCache.stats()
    coverCount.value = coverCache.size()
  } finally {
    cacheLoading.value = false
  }
}

async function clearLocalCaches() {
  if (clearing.value) return
  clearing.value = true
  cacheNotice.value = ''
  try {
    await chapterCache.clear()
    coverCache.clear()
    await refreshCacheStats()
    cacheNotice.value = '已清理本地章节缓存与封面对象缓存（退出登录时也会自动清理）。'
  } finally {
    clearing.value = false
  }
}

onMounted(() => {
  void refreshCacheStats()
})
</script>

<template>
  <section class="stack">
    <div class="page-header">
      <div>
        <h1 class="page-title">个人设置</h1>
        <p class="muted" style="margin: 2px 0 0; font-size: 0.88rem">
          当前账户：{{ auth.user?.username }}
          · 角色 {{ auth.user?.role }}
          <template v-if="auth.user">
            · 本地上传配额 {{ formatSize(auth.user.quotaBytes) }}
          </template>
        </p>
      </div>
    </div>

    <!-- Reading stats card -->
    <ReadingStatsPanel />

    <!-- Personal API Keys (available to all signed-in users) -->
    <ApiKeysPanel
      title="个人 API Keys"
      subtitle="用于外部工具或脚本安全访问你的书架与书源，明文密钥仅在创建瞬间展示一次"
    />

    <!-- Account password change -->
    <ChangePasswordPanel />

    <!-- Local data maintenance -->
    <div class="card stack">
      <div class="row" style="justify-content: space-between">
        <div>
          <h2 style="margin: 0; font-size: 1.05rem">本地数据维护</h2>
          <span class="muted" style="font-size: 0.8rem">
            缓存键已按用户 ID 隔离，并在退出登录或切换账号时自动清空
          </span>
        </div>
        <button
          type="button"
          class="btn-ghost btn-xs"
          :disabled="cacheLoading"
          @click="refreshCacheStats"
        >
          刷新统计
        </button>
      </div>

      <StatusBanner
        v-if="cacheNotice"
        kind="success"
        :message="cacheNotice"
        dismissible
        @dismiss="cacheNotice = ''"
      />

      <div v-if="cacheLoading" class="skeleton-line" style="height: 54px" />
      <div v-else class="stats-grid">
        <div class="state-chip">
          <span class="muted" style="font-size: 0.78rem">章节离线缓存条目</span>
          <strong class="reading-kpi">{{ cacheStats?.entryCount ?? 0 }} 章</strong>
          <span class="muted" style="font-size: 0.76rem">
            存储后端：{{ cacheStats?.backend === 'indexeddb' ? 'IndexedDB' : '内存回退' }}
          </span>
        </div>
        <div class="state-chip">
          <span class="muted" style="font-size: 0.78rem">估算占用空间</span>
          <strong class="reading-kpi">{{ formatSize(cacheStats?.estimatedBytes ?? 0) }}</strong>
          <span class="muted" style="font-size: 0.76rem">
            内存封面缓存：{{ coverCount }} 项
          </span>
        </div>
      </div>

      <div class="row" style="justify-content: flex-end">
        <button
          type="button"
          class="btn-danger btn-sm"
          :disabled="clearing || ((cacheStats?.entryCount ?? 0) === 0 && coverCount === 0)"
          @click="clearLocalCaches"
        >
          {{ clearing ? '清理中...' : '清空本地缓存' }}
        </button>
      </div>
    </div>
  </section>
</template>
