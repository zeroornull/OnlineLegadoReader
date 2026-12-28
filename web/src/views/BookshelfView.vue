<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, type BookshelfItemDto } from '../api/client'
import ArchiveBookModal from '../components/ArchiveBookModal.vue'
import BookCoverCard from '../components/BookCoverCard.vue'
import OfflineCacheModal from '../components/OfflineCacheModal.vue'
import StatusBanner from '../components/StatusBanner.vue'
import { useBookshelfStore, type BookshelfFilter, type BookshelfSort } from '../stores/bookshelf'
import { formatPct, formatRelativeTime } from '../utils/format'

const bookshelf = useBookshelfStore()
const confirmBook = ref<BookshelfItemDto | null>(null)
const archiveTarget = ref<BookshelfItemDto | null>(null)
const cacheTarget = ref<BookshelfItemDto | null>(null)
const deleting = ref(false)
const checkingUpdates = ref(false)
const downloadingBookId = ref<number | null>(null)
const actionError = ref('')
const actionNotice = ref('')

async function downloadBook(item: BookshelfItemDto) {
  if (downloadingBookId.value !== null) return
  downloadingBookId.value = item.bookId
  actionError.value = ''
  actionNotice.value = ''
  try {
    const filename = await api.downloadLocalBookBlob(item.bookId, {
      title: item.name,
      type: item.type,
    })
    actionNotice.value = `已开始下载：${filename}`
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : `下载《${item.name}》失败`
  } finally {
    downloadingBookId.value = null
  }
}

function handleArchived() {
  void bookshelf.load(true)
}

async function runCheckUpdates() {
  if (checkingUpdates.value) return
  checkingUpdates.value = true
  try {
    await bookshelf.checkUpdates()
  } finally {
    checkingUpdates.value = false
  }
}

const filterOptions: ReadonlyArray<{ id: BookshelfFilter; label: string }> = [
  { id: 'ALL', label: '全部' },
  { id: 'ONLINE', label: '在线' },
  { id: 'LOCAL_TXT', label: 'TXT' },
  { id: 'LOCAL_EPUB', label: 'EPUB' },
]

function readerLink(item: BookshelfItemDto) {
  return {
    name: 'reader',
    params: { bookId: item.bookId },
    query: { type: item.type, title: item.name },
  }
}

async function confirmRemove() {
  if (!confirmBook.value) return
  deleting.value = true
  try {
    await bookshelf.removeBook(confirmBook.value)
    confirmBook.value = null
  } finally {
    deleting.value = false
  }
}

onMounted(() => {
  void bookshelf.load(true)
})
</script>

<template>
  <section class="stack">
    <div class="page-header">
      <div>
        <h1 class="page-title">我的书架</h1>
        <p class="muted" style="margin: 2px 0 0; font-size: 0.88rem">
          共 {{ bookshelf.items.length }} 本书籍 · 进度与书签按账号严格隔离
        </p>
      </div>
      <div class="row">
        <button
          type="button"
          class="btn-ghost"
          :disabled="checkingUpdates"
          @click="runCheckUpdates"
        >
          {{ checkingUpdates ? '检查中...' : '检查更新' }}
        </button>
        <RouterLink to="/local-upload">
          <button type="button" class="btn-ghost">导入 TXT / EPUB</button>
        </RouterLink>
        <RouterLink to="/sources">
          <button type="button">搜索与书源</button>
        </RouterLink>
      </div>
    </div>

    <div class="card toolbar-card">
      <div class="pill-group" role="group" aria-label="书籍类型筛选">
        <button
          v-for="opt in filterOptions"
          :key="opt.id"
          type="button"
          class="pill"
          :class="{ active: bookshelf.filterType === opt.id }"
          @click="bookshelf.filterType = opt.id"
        >
          {{ opt.label }}
        </button>
      </div>

      <div class="row" style="gap: 8px">
        <input
          v-model="bookshelf.searchQuery"
          type="search"
          placeholder="筛选书名或作者..."
          style="min-width: 170px"
        />
        <select
          :value="bookshelf.sortBy"
          aria-label="排序方式"
          @change="bookshelf.setSortBy(($event.target as HTMLSelectElement).value as BookshelfSort)"
        >
          <option value="lastRead">最近阅读</option>
          <option value="progress">阅读进度</option>
          <option value="name">书名排序</option>
        </select>
        <div class="segmented segmented-compact">
          <button
            type="button"
            :class="{ active: bookshelf.viewMode === 'grid' }"
            @click="bookshelf.setViewMode('grid')"
          >
            网格
          </button>
          <button
            type="button"
            :class="{ active: bookshelf.viewMode === 'list' }"
            @click="bookshelf.setViewMode('list')"
          >
            列表
          </button>
        </div>
      </div>
    </div>

    <StatusBanner
      v-if="bookshelf.error"
      kind="error"
      :message="bookshelf.error"
      dismissible
      @dismiss="bookshelf.error = ''"
    />
    <StatusBanner
      v-if="bookshelf.notice"
      kind="info"
      :message="bookshelf.notice"
      dismissible
      @dismiss="bookshelf.notice = ''"
    />
    <StatusBanner
      v-if="actionError"
      kind="error"
      :message="actionError"
      dismissible
      @dismiss="actionError = ''"
    />
    <StatusBanner
      v-if="actionNotice"
      kind="info"
      :message="actionNotice"
      dismissible
      @dismiss="actionNotice = ''"
    />

    <!-- Loading skeleton -->
    <div v-if="bookshelf.loading" class="shelf-grid">
      <div v-for="n in 6" :key="n" class="card shelf-skeleton-card">
        <div class="skeleton-cover" />
        <div class="skeleton-line" style="width: 80%" />
        <div class="skeleton-line" style="width: 55%" />
      </div>
    </div>

    <!-- Empty state -->
    <div v-else-if="bookshelf.items.length === 0" class="card empty-state">
      <h3 style="margin: 0 0 6px">书架暂时为空</h3>
      <p class="muted" style="margin: 0 0 16px; max-width: 440px">
        本系统为纯阅读工具，不内置任何小说内容或书源。你可以上传本地 TXT / EPUB 立即阅读，或在「搜索与书源」中导入 Legado 3.0 书源。
      </p>
      <div class="row" style="justify-content: center">
        <RouterLink to="/local-upload"><button type="button">上传本地电子书</button></RouterLink>
        <RouterLink to="/sources"><button type="button" class="btn-ghost">导入书源</button></RouterLink>
      </div>
    </div>

    <div v-else-if="bookshelf.filteredItems.length === 0" class="card empty-state">
      <p class="muted" style="margin: 0">当前筛选条件下没有匹配的书籍。</p>
    </div>

    <!-- Grid mode -->
    <div v-else-if="bookshelf.viewMode === 'grid'" class="shelf-grid">
      <article v-for="item in bookshelf.filteredItems" :key="item.bookId" class="card shelf-card">
        <RouterLink :to="readerLink(item)" class="shelf-cover-link">
          <BookCoverCard
            :book-id="item.bookId"
            :name="item.name"
            :author="item.author"
            :type="item.type"
            :cover-url="item.coverUrl"
          />
          <span v-if="item.hasUpdate" class="update-dot" title="有更新">新</span>
        </RouterLink>

        <div class="shelf-card-body">
          <RouterLink :to="readerLink(item)" class="shelf-book-title ellipsis" :title="item.name">
            {{ item.name }}
          </RouterLink>
          <div class="muted ellipsis" style="font-size: 0.8rem">
            {{ item.author || '未知作者' }} · {{ formatRelativeTime(item.lastReadAt) }}
          </div>
          <div class="progress-bar" :aria-label="`阅读进度 ${formatPct(item.progressPct)}`">
            <div class="progress-fill" :style="{ width: `${Math.max(0, Math.min(100, item.progressPct))}%` }" />
          </div>
          <span class="muted" style="font-size: 0.78rem">
            <template v-if="item.type === 'LOCAL_EPUB'">{{ formatPct(item.progressPct) }}</template>
            <template v-else>第 {{ item.progressChapterIdx + 1 }} 章 · {{ formatPct(item.progressPct) }}</template>
          </span>
          <div class="shelf-card-actions">
            <button
              v-if="item.type === 'ONLINE'"
              type="button"
              class="btn-ghost btn-xs"
              @click="cacheTarget = item"
            >
              缓存
            </button>
            <button
              v-if="item.type === 'ONLINE'"
              type="button"
              class="btn-ghost btn-xs"
              @click="archiveTarget = item"
            >
              导出
            </button>
            <button
              v-else
              type="button"
              class="btn-ghost btn-xs"
              :disabled="downloadingBookId === item.bookId"
              @click="downloadBook(item)"
            >
              {{ downloadingBookId === item.bookId ? '下载中...' : '下载' }}
            </button>
            <button
              type="button"
              class="btn-ghost btn-xs"
              style="color: var(--danger)"
              @click="confirmBook = item"
            >
              移除
            </button>
          </div>
        </div>
      </article>
    </div>

    <!-- List mode -->
    <div v-else class="card list-card">
      <article v-for="item in bookshelf.filteredItems" :key="item.bookId" class="shelf-list-row">
        <RouterLink :to="readerLink(item)" class="shelf-list-cover">
          <BookCoverCard
            :book-id="item.bookId"
            :name="item.name"
            :author="item.author"
            :type="item.type"
            :cover-url="item.coverUrl"
            compact
          />
        </RouterLink>
        <div class="shelf-list-meta">
          <div class="row" style="gap: 8px; flex-wrap: nowrap">
            <RouterLink :to="readerLink(item)" class="shelf-book-title ellipsis">
              {{ item.name }}
            </RouterLink>
            <span v-if="item.hasUpdate" class="badge badge-warn">更新</span>
          </div>
          <div class="muted ellipsis" style="font-size: 0.84rem">
            {{ item.author || '未知作者' }} ·
            <template v-if="item.type === 'LOCAL_EPUB'">EPUB 进度 {{ formatPct(item.progressPct) }}</template>
            <template v-else>第 {{ item.progressChapterIdx + 1 }} 章 · {{ formatPct(item.progressPct) }}</template>
            · {{ formatRelativeTime(item.lastReadAt) }}
          </div>
          <div class="progress-bar" style="max-width: 280px; margin-top: 6px">
            <div class="progress-fill" :style="{ width: `${Math.max(0, Math.min(100, item.progressPct))}%` }" />
          </div>
        </div>
        <div class="row" style="gap: 6px; flex-wrap: wrap; justify-content: flex-end">
          <RouterLink :to="readerLink(item)">
            <button type="button" class="btn-sm">阅读</button>
          </RouterLink>
          <button
            v-if="item.type === 'ONLINE'"
            type="button"
            class="btn-ghost btn-sm"
            @click="cacheTarget = item"
          >
            缓存
          </button>
          <button
            v-if="item.type === 'ONLINE'"
            type="button"
            class="btn-ghost btn-sm"
            @click="archiveTarget = item"
          >
            导出
          </button>
          <button
            v-else
            type="button"
            class="btn-ghost btn-sm"
            :disabled="downloadingBookId === item.bookId"
            @click="downloadBook(item)"
          >
            {{ downloadingBookId === item.bookId ? '下载中...' : '下载' }}
          </button>
          <button
            type="button"
            class="btn-ghost btn-sm"
            style="color: var(--danger)"
            @click="confirmBook = item"
          >
            移除
          </button>
        </div>
      </article>
    </div>

    <!-- Export online book modal -->
    <ArchiveBookModal
      :open="Boolean(archiveTarget)"
      :book-id="archiveTarget?.bookId ?? 0"
      :book-title="archiveTarget?.name ?? ''"
      @close="archiveTarget = null"
      @archived="handleArchived"
    />

    <!-- In-place offline cache modal -->
    <OfflineCacheModal
      :open="Boolean(cacheTarget)"
      :book-id="cacheTarget?.bookId ?? 0"
      :book-title="cacheTarget?.name ?? ''"
      :current-chapter-index="cacheTarget?.progressChapterIdx ?? 0"
      @close="cacheTarget = null"
    />

    <!-- Delete confirmation modal -->
    <Teleport to="body">
      <div v-if="confirmBook" class="modal-backdrop" @click.self="confirmBook = null">
        <div class="card modal-card" role="dialog" aria-modal="true" aria-label="确认移除书籍">
          <h3 style="margin: 0 0 8px">移除书籍</h3>
          <p class="muted" style="margin: 0 0 16px">
            确定从书架中移除《{{ confirmBook.name }}》吗？同时会清理该书的本地章节缓存。
          </p>
          <div class="row" style="justify-content: flex-end">
            <button type="button" class="btn-ghost" :disabled="deleting" @click="confirmBook = null">
              取消
            </button>
            <button type="button" class="btn-danger" :disabled="deleting" @click="confirmRemove">
              {{ deleting ? '移除中...' : '确认移除' }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </section>
</template>
