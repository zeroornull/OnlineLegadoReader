<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import {
  api,
  isOptionalEndpointError,
  type LocalBookDto,
  type UploadHandle,
} from '../api/client'
import BookCoverCard from '../components/BookCoverCard.vue'
import StatusBanner from '../components/StatusBanner.vue'
import { coverCache } from '../services/coverCache'
import { useAuthStore } from '../stores/auth'
import { useBookshelfStore } from '../stores/bookshelf'
import { formatRelativeTime, formatSize } from '../utils/format'

const MAX_CLIENT_BYTES = 50 * 1024 * 1024 // 50 MB client-side guard (matches server MAX_UPLOAD_BYTES)

const auth = useAuthStore()
const bookshelf = useBookshelfStore()
const books = ref<LocalBookDto[]>([])
const loading = ref(true)
const selectedFile = ref<File | null>(null)
const title = ref('')
const dragActive = ref(false)
const uploading = ref(false)
const uploadPct = ref(0)
const uploadedBytes = ref(0)
const totalBytes = ref(0)
const error = ref('')
const notice = ref('')
const downloadingBookId = ref<number | null>(null)
const lastUploaded = ref<LocalBookDto | null>(null)
let activeUpload: UploadHandle | null = null

async function loadBooks() {
  loading.value = true
  try {
    books.value = await api.listLocalBooks()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加载本地书籍失败'
  } finally {
    loading.value = false
  }
}

function validateAndSelect(file: File | null) {
  error.value = ''
  notice.value = ''
  lastUploaded.value = null
  if (!file) {
    selectedFile.value = null
    return
  }
  const lower = file.name.toLowerCase()
  if (!lower.endsWith('.txt') && !lower.endsWith('.epub')) {
    error.value = '仅支持上传 .txt 或 .epub 格式电子书'
    selectedFile.value = null
    return
  }
  if (file.size <= 0) {
    error.value = '文件内容为空'
    selectedFile.value = null
    return
  }
  if (file.size > MAX_CLIENT_BYTES) {
    error.value = `文件大小（${formatSize(file.size)}）超过客户端限制（${formatSize(MAX_CLIENT_BYTES)}）`
    selectedFile.value = null
    return
  }
  selectedFile.value = file
}

function onFileChange(ev: Event) {
  const input = ev.target as HTMLInputElement
  validateAndSelect(input.files?.[0] ?? null)
  input.value = ''
}

function onDrop(ev: DragEvent) {
  dragActive.value = false
  const file = ev.dataTransfer?.files?.[0] ?? null
  validateAndSelect(file)
}

async function upload() {
  if (!selectedFile.value || uploading.value) return
  uploading.value = true
  uploadPct.value = 0
  uploadedBytes.value = 0
  totalBytes.value = selectedFile.value.size
  error.value = ''
  notice.value = ''

  const handle = api.uploadLocalBookWithProgress(
    selectedFile.value,
    title.value || undefined,
    (pct, loaded, total) => {
      uploadPct.value = pct
      uploadedBytes.value = loaded
      totalBytes.value = total
    },
  )
  activeUpload = handle

  try {
    const created = await handle.promise
    lastUploaded.value = created
    selectedFile.value = null
    title.value = ''
    uploadPct.value = 100
    notice.value = `《${created.name}》上传并校验成功！`
    await Promise.all([loadBooks(), bookshelf.load(true)])
  } catch (e) {
    error.value = e instanceof Error ? e.message : '上传失败'
  } finally {
    activeUpload = null
    uploading.value = false
  }
}

function cancelUpload() {
  activeUpload?.abort()
}

async function downloadBook(book: LocalBookDto) {
  if (downloadingBookId.value !== null) return
  downloadingBookId.value = book.id
  error.value = ''
  notice.value = ''
  try {
    const filename = await api.downloadLocalBookBlob(book.id, {
      title: book.name,
      type: book.type,
    })
    notice.value = `已开始下载：${filename}`
  } catch (e) {
    error.value = e instanceof Error ? e.message : `下载《${book.name}》失败`
  } finally {
    downloadingBookId.value = null
  }
}

async function deleteBook(book: LocalBookDto) {
  error.value = ''
  notice.value = ''
  try {
    await api.deleteLocalBook(book.id)
    if (auth.user?.id !== undefined) {
      coverCache.invalidateBook(auth.user.id, book.id)
    }
    books.value = books.value.filter((b) => b.id !== book.id)
    void bookshelf.load(true)
    notice.value = `已删除《${book.name}》`
  } catch (e) {
    if (isOptionalEndpointError(e)) {
      notice.value = '后端尚未启用本地书籍删除接口（DELETE /api/local-books/{id}），待 app-api 联调后生效。'
    } else {
      error.value = e instanceof Error ? e.message : '删除失败'
    }
  }
}

onMounted(() => {
  void loadBooks()
})

onBeforeUnmount(() => {
  activeUpload?.abort()
})
</script>

<template>
  <section class="stack">
    <div class="page-header">
      <div>
        <h1 class="page-title">本地电子书导入</h1>
        <p class="muted" style="margin: 2px 0 0; font-size: 0.88rem">
          仅限本人可见；后端自动执行 TXT 编码识别/智能分章及 EPUB 魔数与 Zip Bomb 安全校验。
        </p>
      </div>
    </div>

    <div class="card stack">
      <div
        class="dropzone"
        :class="{ 'dropzone-active': dragActive }"
        @dragover.prevent="dragActive = true"
        @dragleave.prevent="dragActive = false"
        @drop.prevent="onDrop"
      >
        <div class="dropzone-icon" aria-hidden="true">TXT / EPUB</div>
        <div v-if="!selectedFile" class="stack" style="align-items: center; gap: 6px">
          <strong>拖拽文件到这里，或点击选择电子书</strong>
          <span class="muted" style="font-size: 0.84rem">支持 .txt 与 .epub · 单文件上限 50 MB</span>
          <label class="btn-ghost file-btn" style="margin-top: 6px">
            选择文件
            <input type="file" accept=".txt,.epub" hidden @change="onFileChange" />
          </label>
        </div>
        <div v-else class="stack" style="align-items: center; gap: 6px">
          <strong>{{ selectedFile.name }}</strong>
          <span class="muted" style="font-size: 0.84rem">{{ formatSize(selectedFile.size) }}</span>
          <button type="button" class="btn-ghost btn-xs" :disabled="uploading" @click="selectedFile = null">
            重新选择
          </button>
        </div>
      </div>

      <form class="row upload-title-form" @submit.prevent="upload">
        <input
          v-model="title"
          placeholder="自定义书名（可选，留空自动解析）"
          :disabled="uploading"
          class="upload-title-input"
          enterkeyhint="done"
        />
        <button type="submit" class="upload-submit-btn" :disabled="!selectedFile || uploading">
          {{ uploading ? `上传中 ${uploadPct.toFixed(0)}%` : '上传并导入书架' }}
        </button>
        <button v-if="uploading" type="button" class="btn-danger" @click="cancelUpload">取消</button>
      </form>

      <div v-if="uploading" class="stack" style="gap: 6px">
        <div class="progress-bar progress-bar-lg">
          <div class="progress-fill" :style="{ width: `${uploadPct}%` }" />
        </div>
        <span class="muted" style="font-size: 0.8rem">
          {{ formatSize(uploadedBytes) }} / {{ formatSize(totalBytes) }}（{{ uploadPct.toFixed(1) }}%）
        </span>
      </div>

      <StatusBanner v-if="error" kind="error" :message="error" dismissible @dismiss="error = ''" />
      <StatusBanner v-if="notice" kind="success" :message="notice" />

      <div v-if="lastUploaded" class="row" style="justify-content: flex-end">
        <RouterLink
          :to="{
            name: 'reader',
            params: { bookId: lastUploaded.id },
            query: { type: lastUploaded.type, title: lastUploaded.name },
          }"
        >
          <button type="button">立即阅读《{{ lastUploaded.name }}》</button>
        </RouterLink>
      </div>
    </div>

    <div class="card stack">
      <div class="row" style="justify-content: space-between">
        <h2 style="margin: 0; font-size: 1.05rem">我上传的本地书（{{ books.length }}）</h2>
      </div>

      <div v-if="loading" class="stack">
        <div class="skeleton-line" />
        <div class="skeleton-line" style="width: 70%" />
      </div>

      <p v-else-if="books.length === 0" class="muted" style="margin: 0">暂无本地电子书。</p>

      <div v-else class="shelf-grid">
        <article v-for="book in books" :key="book.id" class="card shelf-card" style="margin-bottom: 0">
          <RouterLink
            :to="{
              name: 'reader',
              params: { bookId: book.id },
              query: { type: book.type, title: book.name },
            }"
            class="shelf-cover-link"
          >
            <BookCoverCard
              :book-id="book.id"
              :name="book.name"
              :author="book.author"
              :type="book.type"
              :cover-url="book.coverUrl"
            />
          </RouterLink>
          <div class="shelf-card-body">
            <strong class="shelf-card-title">{{ book.name }}</strong>
            <span class="muted" style="font-size: 0.78rem">
              {{ formatSize(book.fileSize) }} · {{ formatRelativeTime(book.updatedAt) }}
            </span>
            <div class="shelf-card-actions" style="margin-top: 4px">
              <RouterLink
                :to="{
                  name: 'reader',
                  params: { bookId: book.id },
                  query: { type: book.type, title: book.name },
                }"
                style="flex: 1; min-width: 52px"
              >
                <button type="button" class="btn-sm" style="width: 100%">阅读</button>
              </RouterLink>
              <button
                type="button"
                class="btn-ghost btn-xs"
                :disabled="downloadingBookId === book.id"
                @click="downloadBook(book)"
              >
                {{ downloadingBookId === book.id ? '下载中...' : '下载' }}
              </button>
              <button
                type="button"
                class="btn-ghost btn-xs"
                style="color: var(--danger)"
                @click="deleteBook(book)"
              >
                删除
              </button>
            </div>
          </div>
        </article>
      </div>
    </div>
  </section>
</template>
