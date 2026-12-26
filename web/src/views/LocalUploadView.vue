<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, type LocalBookDto } from '../api/client'

const books = ref<LocalBookDto[]>([])
const selectedFile = ref<File | null>(null)
const title = ref('')
const uploading = ref(false)
const error = ref('')

async function loadBooks() {
  try {
    books.value = await api.listLocalBooks()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加载本地书籍失败'
  }
}

function onFileChange(ev: Event) {
  const input = ev.target as HTMLInputElement
  selectedFile.value = input.files?.[0] ?? null
}

async function upload() {
  if (!selectedFile.value) return
  uploading.value = true
  error.value = ''
  try {
    await api.uploadLocalBook(selectedFile.value, title.value || undefined)
    selectedFile.value = null
    title.value = ''
    await loadBooks()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '上传失败'
  } finally {
    uploading.value = false
  }
}

function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

onMounted(() => {
  void loadBooks()
})
</script>

<template>
  <section class="stack">
    <div class="card stack">
      <h2 style="margin: 0">导入本地电子书（TXT / EPUB）</h2>
      <p class="muted">
        仅限本人可见。后端自动进行 TXT 编码识别与流式分章，以及 EPUB 魔数与 Zip Bomb 安全校验。
      </p>
      <form class="row" @submit.prevent="upload">
        <input type="file" accept=".txt,.epub" @change="onFileChange" />
        <input v-model="title" placeholder="自定义书名（可选）" />
        <button type="submit" :disabled="!selectedFile || uploading">
          {{ uploading ? '上传并校验中...' : '上传' }}
        </button>
      </form>
      <p v-if="error" class="error">{{ error }}</p>
    </div>

    <div class="card stack">
      <h3 style="margin: 0">我上传的本地书</h3>
      <p v-if="books.length === 0" class="muted">暂无本地电子书。</p>
      <div v-else class="grid">
        <article v-for="book in books" :key="book.id" class="card stack" style="margin-bottom: 0">
          <div class="row" style="justify-content: space-between">
            <strong>{{ book.name }}</strong>
            <span class="badge">{{ book.type }}</span>
          </div>
          <span class="muted">大小：{{ formatSize(book.fileSize) }}</span>
          <RouterLink :to="{ name: 'reader', params: { bookId: book.id }, query: { type: book.type } }">
            <button style="width: 100%">开始阅读</button>
          </RouterLink>
        </article>
      </div>
    </div>
  </section>
</template>
