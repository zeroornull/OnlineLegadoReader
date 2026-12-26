<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, type BookshelfItemDto } from '../api/client'

const items = ref<BookshelfItemDto[]>([])
const loading = ref(true)
const error = ref('')

async function load() {
  loading.value = true
  error.value = ''
  try {
    items.value = await api.listBookshelf()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加载书架失败'
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  void load()
})
</script>

<template>
  <section>
    <div class="row" style="justify-content: space-between; margin-bottom: 14px">
      <h2 style="margin: 0">我的书架</h2>
      <div class="row">
        <RouterLink to="/local-upload"><button class="btn-ghost">导入本地 TXT / EPUB</button></RouterLink>
        <RouterLink to="/sources"><button>搜索与书源</button></RouterLink>
      </div>
    </div>

    <p v-if="error" class="error">{{ error }}</p>
    <p v-else-if="loading" class="muted">加载中...</p>
    <div v-else-if="items.length === 0" class="card">
      <p class="muted">书架为空。本系统不内置任何书籍或书源，请先导入书源或上传本地 TXT/EPUB 文件。</p>
    </div>

    <div v-else class="grid">
      <article v-for="item in items" :key="item.bookId" class="card stack">
        <div class="row" style="justify-content: space-between">
          <strong>{{ item.name }}</strong>
          <span class="badge">{{ item.type }}</span>
        </div>
        <span class="muted">作者：{{ item.author || '未知' }}</span>
        <span class="muted">
          进度：第 {{ item.progressChapterIdx + 1 }} 章 · {{ item.progressPct.toFixed(1) }}%
        </span>
        <RouterLink :to="{ name: 'reader', params: { bookId: item.bookId }, query: { type: item.type } }">
          <button style="width: 100%">继续阅读</button>
        </RouterLink>
      </article>
    </div>
  </section>
</template>
