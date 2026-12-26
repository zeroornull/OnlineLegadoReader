import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type AddBookshelfPayload,
  type BookshelfItemDto,
  type BookType,
  type CheckUpdatesResult,
  type UpdateProgressPayload,
} from '../api/client'
import { chapterCache } from '../services/chapterCache'
import { coverCache } from '../services/coverCache'
import { useAuthStore } from './auth'

export type BookshelfSort = 'lastRead' | 'name' | 'progress'
export type BookshelfFilter = 'ALL' | BookType
export type BookshelfViewMode = 'grid' | 'list'

const UI_PREF_KEY = 'or_bookshelf_ui'

function loadUiPref(): { viewMode: BookshelfViewMode; sortBy: BookshelfSort } {
  try {
    const raw = localStorage.getItem(UI_PREF_KEY)
    if (!raw) return { viewMode: 'grid', sortBy: 'lastRead' }
    const parsed = JSON.parse(raw) as Partial<{ viewMode: BookshelfViewMode; sortBy: BookshelfSort }>
    return {
      viewMode: parsed.viewMode === 'list' ? 'list' : 'grid',
      sortBy: parsed.sortBy === 'name' || parsed.sortBy === 'progress' ? parsed.sortBy : 'lastRead',
    }
  } catch {
    return { viewMode: 'grid', sortBy: 'lastRead' }
  }
}

export const useBookshelfStore = defineStore('bookshelf', () => {
  const initialUi = loadUiPref()
  const items = ref<BookshelfItemDto[]>([])
  const loading = ref(false)
  const loaded = ref(false)
  const error = ref('')
  const notice = ref('')
  const viewMode = ref<BookshelfViewMode>(initialUi.viewMode)
  const sortBy = ref<BookshelfSort>(initialUi.sortBy)
  const filterType = ref<BookshelfFilter>('ALL')
  const searchQuery = ref('')
  let requestGen = 0

  function reset() {
    requestGen += 1
    items.value = []
    loading.value = false
    loaded.value = false
    error.value = ''
    notice.value = ''
    filterType.value = 'ALL'
    searchQuery.value = ''
  }

  function persistUi() {
    try {
      localStorage.setItem(UI_PREF_KEY, JSON.stringify({ viewMode: viewMode.value, sortBy: sortBy.value }))
    } catch {
      // ignore
    }
  }

  function setViewMode(mode: BookshelfViewMode) {
    viewMode.value = mode
    persistUi()
  }

  function setSortBy(sort: BookshelfSort) {
    sortBy.value = sort
    persistUi()
  }

  const filteredItems = computed(() => {
    const q = searchQuery.value.trim().toLowerCase()
    const list = items.value.filter((item) => {
      if (filterType.value !== 'ALL' && item.type !== filterType.value) return false
      if (q && !item.name.toLowerCase().includes(q) && !item.author.toLowerCase().includes(q)) {
        return false
      }
      return true
    })

    return [...list].sort((a, b) => {
      if (sortBy.value === 'name') return a.name.localeCompare(b.name, 'zh-CN')
      if (sortBy.value === 'progress') return b.progressPct - a.progressPct
      return (b.lastReadAt || 0) - (a.lastReadAt || 0)
    })
  })

  function findByBookId(bookId: number): BookshelfItemDto | undefined {
    return items.value.find((item) => item.bookId === bookId)
  }

  async function load(force = false) {
    if (loading.value) return
    if (loaded.value && !force) return
    const gen = requestGen
    loading.value = true
    error.value = ''
    try {
      const nextItems = await api.listBookshelf()
      if (gen !== requestGen) return
      items.value = nextItems
      loaded.value = true
    } catch (e) {
      if (gen !== requestGen) return
      error.value = e instanceof Error ? e.message : '加载书架失败'
    } finally {
      if (gen === requestGen) loading.value = false
    }
  }

  async function addBook(payload: AddBookshelfPayload): Promise<BookshelfItemDto | null> {
    error.value = ''
    notice.value = ''
    try {
      const added = await api.addToBookshelf(payload)
      const idx = items.value.findIndex((i) => i.bookId === added.bookId)
      if (idx >= 0) items.value[idx] = added
      else items.value.unshift(added)
      notice.value = `已将《${added.name}》加入书架`
      return added
    } catch (e) {
      if (isOptionalEndpointError(e)) {
        notice.value = '后端尚未启用在线书架入库接口（POST /api/bookshelf），待 app-api 联调后自动生效。'
        return null
      }
      error.value = e instanceof Error ? e.message : '加入书架失败'
      throw e
    }
  }

  async function removeBook(book: BookshelfItemDto): Promise<boolean> {
    error.value = ''
    notice.value = ''
    const auth = useAuthStore()
    const userId = auth.user?.id
    try {
      await api.removeFromBookshelf(book.bookId)
      items.value = items.value.filter((i) => i.bookId !== book.bookId)
      if (userId !== undefined) {
        await chapterCache.deleteBook(userId, `${book.type}:${book.bookId}`)
        coverCache.invalidateBook(userId, book.bookId)
      }
      return true
    } catch (e) {
      if (isOptionalEndpointError(e)) {
        // Fallback for local books if dedicated DELETE /api/local-books/{id} exists
        if (book.type === 'LOCAL_TXT' || book.type === 'LOCAL_EPUB') {
          try {
            await api.deleteLocalBook(book.bookId)
            items.value = items.value.filter((i) => i.bookId !== book.bookId)
            if (userId !== undefined) {
              await chapterCache.deleteBook(userId, `${book.type}:${book.bookId}`)
              coverCache.invalidateBook(userId, book.bookId)
            }
            return true
          } catch (inner) {
            if (!isOptionalEndpointError(inner)) {
              error.value = inner instanceof Error ? inner.message : '移除书籍失败'
              return false
            }
          }
        }
        notice.value = '后端尚未启用书架删除接口（DELETE /api/bookshelf/{id}），待 app-api 联调后生效。'
        return false
      }
      error.value = e instanceof Error ? e.message : '移除书籍失败'
      return false
    }
  }

  function patchLocalProgress(payload: UpdateProgressPayload) {
    const item = findByBookId(payload.bookId)
    if (!item) return
    if (typeof payload.chapterIdx === 'number') item.progressChapterIdx = payload.chapterIdx
    if (payload.cfi !== undefined) item.progressCfi = payload.cfi
    if (typeof payload.pct === 'number') item.progressPct = Math.max(0, Math.min(100, payload.pct))
    if (typeof payload.textPos === 'number') item.progressTextPos = payload.textPos
    item.lastReadAt = Date.now()
  }

  async function syncProgress(payload: UpdateProgressPayload): Promise<void> {
    patchLocalProgress(payload)
    await api.updateProgress(payload)
  }

  async function checkUpdates(): Promise<CheckUpdatesResult | null> {
    error.value = ''
    notice.value = ''
    try {
      const result = await api.checkBookshelfUpdates()
      await load(true)
      const skippedText = result.skipped ? `，跳过 ${result.skipped} 本` : ''
      const failedText = result.failed ? `，失败 ${result.failed} 本` : ''
      notice.value = `更新检查完成：已检查 ${result.checked} 本，发现更新 ${result.updated} 本${skippedText}${failedText}`
      return result
    } catch (e) {
      if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
        notice.value = '后端尚未启用书架更新检查接口（POST /api/bookshelf/check-updates）。'
        return null
      }
      error.value = e instanceof Error ? e.message : '检查更新失败'
      return null
    }
  }

  return {
    items,
    filteredItems,
    loading,
    loaded,
    error,
    notice,
    viewMode,
    sortBy,
    filterType,
    searchQuery,
    setViewMode,
    setSortBy,
    findByBookId,
    load,
    addBook,
    removeBook,
    patchLocalProgress,
    syncProgress,
    checkUpdates,
    reset,
  }
})
