<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  api,
  isOptionalEndpointError,
  type BookmarkDto,
  type BookshelfItemDto,
  type BookType,
  type ChapterMetaDto,
} from '../api/client'
import EpubReaderPane from '../components/EpubReaderPane.vue'
import ReaderSettingsSheet from '../components/ReaderSettingsSheet.vue'
import StatusBanner from '../components/StatusBanner.vue'
import SwitchSourceModal from '../components/SwitchSourceModal.vue'
import VirtualTocDrawer, { type TocDrawerItem } from '../components/VirtualTocDrawer.vue'
import type { FlattenedTocEntry, FoliateRelocateDetail } from '../reader/foliateAdapter'
import { chapterCache } from '../services/chapterCache'
import { useAuthStore } from '../stores/auth'
import { useBookshelfStore } from '../stores/bookshelf'
import { useReaderPrefsStore } from '../stores/readerPrefs'
import type { SwitchCandidateDto } from '../api/types'
import {
  buildSwitchedReaderQuery,
  formatDateTime,
  splitParagraphs,
  stripLeadingDuplicateHeading,
} from '../utils/format'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const prefs = useReaderPrefsStore()
const bookshelf = useBookshelfStore()

const bookId = computed(() => Number(route.params.bookId))
const resolvedType = ref<BookType>(normalizeType(route.query.type))
const bookTitle = ref(typeof route.query.title === 'string' ? route.query.title : '')
const bookKey = computed(() => `${resolvedType.value}:${bookId.value}`)

function normalizeType(raw: unknown): BookType {
  if (raw === 'LOCAL_EPUB' || raw === 'LOCAL_TXT' || raw === 'ONLINE') return raw
  return 'LOCAL_TXT'
}

// Chrome / drawers
const chromeVisible = ref(true)
const tocOpen = ref(false)
const settingsOpen = ref(false)
const bookmarksOpen = ref(false)
const switchSourceOpen = ref(false)
const currentSourceId = ref<number | null>(null)

// Text reader state (LOCAL_TXT & ONLINE)
const chapters = ref<ChapterMetaDto[]>([])
const currentChapterIdx = ref(0)
const chapterTitle = ref('')
const paragraphs = ref<string[]>([])
const displayParagraphs = computed(() =>
  stripLeadingDuplicateHeading(chapterTitle.value, paragraphs.value),
)
const servedFromCache = ref(false)
const optionalNotice = ref('')

// Paged layout state (CSS column pagination)
const pagedViewportRef = ref<HTMLElement | null>(null)
const pagedContentRef = ref<HTMLElement | null>(null)
const scrollContainerRef = ref<HTMLElement | null>(null)
const pagedWidth = ref(720)
const pagedGap = 48
const currentPage = ref(0)
const totalPages = ref(1)
let pagedResizeObserver: ResizeObserver | null = null

// EPUB state
const epubPaneRef = ref<InstanceType<typeof EpubReaderPane> | null>(null)
const epubReady = ref(false)
const epubToc = ref<FlattenedTocEntry[]>([])
const epubCfi = ref<string | null>(null)
const epubInitialCfi = ref<string | null>(null)
const epubActiveHref = ref<string | null>(null)
const epubPct = ref(0)

// Bookmarks state
const bookmarks = ref<BookmarkDto[]>([])
const bookmarksUnsupported = ref(false)
const bookmarkNotice = ref('')
const bookmarkBusy = ref(false)

// Status / loading
const loading = ref(true)
const error = ref('')
const syncHint = ref('')

// Debounced progress sync state
type ProgressSnapshot = {
  bookId: number
  chapterIdx: number
  cfi: string | null
  pct: number
  textPos: number
}
let progressTimer: ReturnType<typeof setTimeout> | null = null
let progressTimerBookId: number | null = null
let pendingProgress: ProgressSnapshot | null = null
let latestProgress: ProgressSnapshot | null = null
let switchingFromBookId: number | null = null
let readerInitGen = 0

const isEpub = computed(() => resolvedType.value === 'LOCAL_EPUB')

const tocItems = computed<TocDrawerItem[]>(() => {
  if (isEpub.value) {
    return epubToc.value.map((entry) => ({
      key: `${entry.index}:${entry.href}`,
      index: entry.index,
      title: entry.title,
      href: entry.href,
      level: entry.level,
    }))
  }
  return chapters.value.map((ch) => ({
    key: ch.index,
    index: ch.index,
    title: ch.title,
    isVip: ch.isVip,
  }))
})

const currentLocator = computed(() => {
  if (isEpub.value) return epubCfi.value ?? `pct:${epubPct.value.toFixed(2)}`
  return `ch:${currentChapterIdx.value}:p:${currentPage.value}`
})

const currentBookmark = computed(() =>
  bookmarks.value.find(
    (b) =>
      b.locator === currentLocator.value ||
      (!isEpub.value && b.chapterIdx === currentChapterIdx.value),
  ),
)

const displayPct = computed(() => {
  if (isEpub.value) return epubPct.value
  if (chapters.value.length === 0) return 0
  const pageFrac = prefs.mode === 'paged' && totalPages.value > 0
    ? (currentPage.value + 1) / totalPages.value
    : 1
  return Math.min(100, ((currentChapterIdx.value + pageFrac) / chapters.value.length) * 100)
})

const readerThemeVars = computed(() => ({
  '--r-bg': prefs.themeSpec.bg,
  '--r-fg': prefs.themeSpec.fg,
  '--r-muted': prefs.themeSpec.muted,
  '--r-border': prefs.themeSpec.border,
  '--r-accent': prefs.themeSpec.accent,
  '--r-font': prefs.fontFamilyCss,
  '--r-font-size': `${prefs.fontSize}px`,
  '--r-line-height': String(prefs.lineHeight),
  '--r-para-gap': `${prefs.paragraphSpacing}em`,
  '--r-page-width': `${prefs.pageWidth}px`,
  '--r-indent': prefs.textIndent ? '2em' : '0',
}))

const pagedColumnStyle = computed(() => {
  const stride = pagedWidth.value + pagedGap
  return {
    columnWidth: `${pagedWidth.value}px`,
    columnGap: `${pagedGap}px`,
    transform: `translate3d(${-currentPage.value * stride}px, 0, 0)`,
  }
})

// ---------- Progress Sync ----------
function cancelPendingProgress(targetBookId?: number) {
  if (
    progressTimer &&
    (targetBookId === undefined || progressTimerBookId === null || progressTimerBookId === targetBookId)
  ) {
    clearTimeout(progressTimer)
    progressTimer = null
    progressTimerBookId = null
  }
  if (targetBookId === undefined || pendingProgress?.bookId === targetBookId) {
    pendingProgress = null
  }
  if (targetBookId === undefined || latestProgress?.bookId === targetBookId) {
    latestProgress = null
  }
}

function recordProgress(payload: { chapterIdx: number; cfi: string | null; pct: number; textPos?: number }, flushNow = false) {
  const activeBookId = bookId.value
  if (!Number.isFinite(activeBookId) || activeBookId <= 0) return
  if (switchingFromBookId !== null && switchingFromBookId === activeBookId) return

  const next: ProgressSnapshot = {
    bookId: activeBookId,
    chapterIdx: payload.chapterIdx,
    cfi: payload.cfi,
    pct: Math.max(0, Math.min(100, payload.pct)),
    textPos: payload.textPos ?? 0,
  }
  latestProgress = next
  pendingProgress = next
  bookshelf.patchLocalProgress(next)

  if (progressTimer) {
    clearTimeout(progressTimer)
    progressTimer = null
    progressTimerBookId = null
  }
  if (flushNow) {
    void flushProgress()
    return
  }
  syncHint.value = '待同步...'
  progressTimerBookId = activeBookId
  progressTimer = setTimeout(() => {
    void flushProgress()
  }, 3000)
}

async function flushProgress(useKeepalive = false) {
  if (progressTimer) {
    clearTimeout(progressTimer)
    progressTimer = null
    progressTimerBookId = null
  }
  const payload = pendingProgress
  if (!payload || !Number.isFinite(payload.bookId) || payload.bookId <= 0) return
  if (switchingFromBookId !== null && switchingFromBookId === payload.bookId) {
    pendingProgress = null
    latestProgress = null
    return
  }
  pendingProgress = null

  if (useKeepalive) {
    api.updateProgressKeepalive(payload)
    return
  }

  try {
    await api.updateProgress(payload)
    if (bookId.value === payload.bookId) {
      syncHint.value = '已同步'
    }
  } catch {
    // Re-queue latest only if still on the same book and not switched away
    if (
      latestProgress &&
      latestProgress.bookId === payload.bookId &&
      switchingFromBookId !== payload.bookId &&
      !pendingProgress
    ) {
      pendingProgress = latestProgress
    }
    if (bookId.value === payload.bookId) {
      syncHint.value = '同步失败'
    }
  }
}

// ---------- Chapter Fetchers & Cache ----------
async function fetchChapterFromNetwork(idx: number): Promise<{ title: string; content: string; paragraphs?: string[] }> {
  if (resolvedType.value === 'LOCAL_TXT') {
    const res = await api.getTxtChapter(bookId.value, idx)
    return { title: res.title, content: res.content }
  }
  const res = await api.getBookChapter(bookId.value, idx)
  return { title: res.title, content: res.content, paragraphs: res.paragraphs }
}

async function loadTextChapter(idx: number, opts: { goToLastPage?: boolean } = {}) {
  if (chapters.value.length > 0 && (idx < 0 || idx >= chapters.value.length)) return
  const activeBookId = bookId.value
  const activeRunGen = readerInitGen
  if (pendingProgress && pendingProgress.bookId === activeBookId) {
    void flushProgress()
  }

  error.value = ''
  servedFromCache.value = false
  const userId = auth.user?.id
  const activeBookKey = bookKey.value
  const cached = userId !== undefined ? await chapterCache.get(userId, activeBookKey, idx) : null
  if (activeRunGen !== readerInitGen || bookId.value !== activeBookId || switchingFromBookId === activeBookId) {
    return
  }

  if (cached) {
    currentChapterIdx.value = idx
    chapterTitle.value = cached.title
    paragraphs.value = cached.paragraphs
    servedFromCache.value = true
    loading.value = false
  } else {
    loading.value = true
    try {
      const fetched = await fetchChapterFromNetwork(idx)
      if (activeRunGen !== readerInitGen || bookId.value !== activeBookId || switchingFromBookId === activeBookId) {
        return
      }
      const paras =
        fetched.paragraphs && fetched.paragraphs.length > 0
          ? fetched.paragraphs
          : splitParagraphs(fetched.content)
      currentChapterIdx.value = idx
      chapterTitle.value = fetched.title
      paragraphs.value = paras
      servedFromCache.value = false
      if (userId !== undefined && auth.user?.id === userId) {
        await chapterCache.put(userId, activeBookKey, idx, fetched.title, paras)
      }
    } catch (e) {
      if (activeRunGen !== readerInitGen || bookId.value !== activeBookId || switchingFromBookId === activeBookId) {
        return
      }
      if (isOptionalEndpointError(e) && resolvedType.value === 'ONLINE') {
        optionalNotice.value =
          '后端尚未启用在线章节读取接口（GET /api/books/{id}/chapters/{idx}），待 app-api 联调后自动生效。'
      } else {
        error.value = e instanceof Error ? e.message : '加载章节失败'
      }
      loading.value = false
      return
    } finally {
      if (activeRunGen === readerInitGen && bookId.value === activeBookId) {
        loading.value = false
      }
    }
  }

  await nextTick()
  if (activeRunGen !== readerInitGen || bookId.value !== activeBookId || switchingFromBookId === activeBookId) {
    return
  }
  if (prefs.mode === 'paged') {
    measurePagedLayout(opts.goToLastPage ? 'end' : 'start')
  } else if (scrollContainerRef.value) {
    scrollContainerRef.value.scrollTop = opts.goToLastPage ? scrollContainerRef.value.scrollHeight : 0
  } else {
    window.scrollTo({ top: 0 })
  }

  if (prefs.autoHideToolbar) {
    chromeVisible.value = false
  }

  const pct = chapters.value.length > 0 ? ((idx + 1) / chapters.value.length) * 100 : 0
  recordProgress({ chapterIdx: idx, cfi: null, pct, textPos: 0 }, false)

  // Low-priority background prefetch for N+1 and N+2
  if (userId !== undefined && auth.user?.id === userId) {
    chapterCache.schedulePrefetch(
      userId,
      activeBookKey,
      idx,
      chapters.value.length,
      fetchChapterFromNetwork,
      [1, 2],
    )
  }
}

// ---------- Pagination Math ----------
function measurePagedLayout(position: 'start' | 'end' | 'keep' = 'keep') {
  if (prefs.mode !== 'paged') return
  const vp = pagedViewportRef.value
  const content = pagedContentRef.value
  if (!vp || !content) return

  const innerWidth = Math.max(260, Math.min(vp.clientWidth - 32, prefs.pageWidth))
  pagedWidth.value = innerWidth

  void nextTick(() => {
    const stride = innerWidth + pagedGap
    const sw = content.scrollWidth
    const computedPages = Math.max(1, Math.ceil((sw + pagedGap - 2) / stride))
    totalPages.value = computedPages
    if (position === 'start') {
      currentPage.value = 0
    } else if (position === 'end') {
      currentPage.value = computedPages - 1
    } else {
      currentPage.value = Math.min(currentPage.value, computedPages - 1)
    }
  })
}

async function turnNext() {
  if (isEpub.value) {
    await epubPaneRef.value?.next()
    return
  }
  if (prefs.mode === 'paged') {
    if (currentPage.value < totalPages.value - 1) {
      currentPage.value += 1
      recordProgress({
        chapterIdx: currentChapterIdx.value,
        cfi: null,
        pct: displayPct.value,
        textPos: currentPage.value,
      })
      return
    }
  } else if (scrollContainerRef.value) {
    const scroller = scrollContainerRef.value
    if (scroller.scrollTop + scroller.clientHeight < scroller.scrollHeight - 24) {
      scroller.scrollBy({ top: Math.round(scroller.clientHeight * 0.85), behavior: 'smooth' })
      return
    }
  }
  if (currentChapterIdx.value < chapters.value.length - 1) {
    await loadTextChapter(currentChapterIdx.value + 1)
  }
}

async function turnPrev() {
  if (isEpub.value) {
    await epubPaneRef.value?.prev()
    return
  }
  if (prefs.mode === 'paged') {
    if (currentPage.value > 0) {
      currentPage.value -= 1
      recordProgress({
        chapterIdx: currentChapterIdx.value,
        cfi: null,
        pct: displayPct.value,
        textPos: currentPage.value,
      })
      return
    }
  } else if (scrollContainerRef.value) {
    const scroller = scrollContainerRef.value
    if (scroller.scrollTop > 24) {
      scroller.scrollBy({ top: -Math.round(scroller.clientHeight * 0.85), behavior: 'smooth' })
      return
    }
  }
  if (currentChapterIdx.value > 0) {
    await loadTextChapter(currentChapterIdx.value - 1, { goToLastPage: prefs.mode === 'paged' })
  }
}

function toggleChrome() {
  chromeVisible.value = !chromeVisible.value
}

function handleTextTapZone(zone: 'left' | 'center' | 'right') {
  const selection = window.getSelection()?.toString() ?? ''
  if (selection.length > 0) return
  if (zone === 'center') {
    toggleChrome()
  } else if (zone === 'left') {
    void turnPrev()
  } else {
    void turnNext()
  }
}

function handleScrollAreaClick() {
  const selection = window.getSelection()?.toString() ?? ''
  if (selection.length > 0) return
  toggleChrome()
}

// ---------- TOC Selection ----------
function handleTocSelect(item: TocDrawerItem) {
  tocOpen.value = false
  if (isEpub.value) {
    if (item.href) void epubPaneRef.value?.goTo(item.href)
    return
  }
  void loadTextChapter(item.index)
}

// ---------- EPUB Callbacks ----------
function handleEpubRelocate(detail: FoliateRelocateDetail) {
  if (detail.cfi) epubCfi.value = detail.cfi
  epubPct.value = (detail.fraction ?? 0) * 100
  if (detail.tocItem?.href) epubActiveHref.value = detail.tocItem.href
  recordProgress({
    chapterIdx: detail.index ?? 0,
    cfi: epubCfi.value,
    pct: epubPct.value,
    textPos: 0,
  })
}

// ---------- Bookmarks ----------
async function loadBookmarks() {
  bookmarksUnsupported.value = false
  bookmarkNotice.value = ''
  try {
    bookmarks.value = await api.listBookmarks(bookId.value)
  } catch (e) {
    if (isOptionalEndpointError(e)) {
      bookmarksUnsupported.value = true
      bookmarkNotice.value = '后端尚未启用书签接口（/api/books/{id}/bookmarks），待 app-api 联调后自动支持云端同步。'
    }
  }
}

async function toggleBookmark() {
  if (bookmarkBusy.value) return
  bookmarkBusy.value = true
  bookmarkNotice.value = ''
  try {
    if (currentBookmark.value) {
      await api.deleteBookmark(currentBookmark.value.id)
      bookmarks.value = bookmarks.value.filter((b) => b.id !== currentBookmark.value?.id)
      syncHint.value = '已移除书签'
    } else {
      const excerpt = isEpub.value
        ? `EPUB 进度 ${epubPct.value.toFixed(1)}%`
        : (displayParagraphs.value[0] ?? chapterTitle.value).slice(0, 80)
      const created = await api.createBookmark(bookId.value, {
        chapterIdx: currentChapterIdx.value,
        locator: currentLocator.value,
        excerpt,
      })
      bookmarks.value = [created, ...bookmarks.value]
      syncHint.value = '已添加书签'
    }
  } catch (e) {
    if (isOptionalEndpointError(e)) {
      bookmarksUnsupported.value = true
      bookmarkNotice.value = '书签接口（POST /api/books/{id}/bookmarks）待 app-api 联调后生效。'
      bookmarksOpen.value = true
    } else {
      bookmarkNotice.value = e instanceof Error ? e.message : '书签操作失败'
    }
  } finally {
    bookmarkBusy.value = false
  }
}

async function removeBookmark(bm: BookmarkDto) {
  try {
    await api.deleteBookmark(bm.id)
    bookmarks.value = bookmarks.value.filter((b) => b.id !== bm.id)
  } catch (e) {
    bookmarkNotice.value = e instanceof Error ? e.message : '删除书签失败'
  }
}

function jumpToBookmark(bm: BookmarkDto) {
  bookmarksOpen.value = false
  if (isEpub.value) {
    void epubPaneRef.value?.goTo(bm.locator)
  } else {
    void loadTextChapter(bm.chapterIdx)
  }
}

// ---------- Keyboard Shortcuts ----------
function handleKeydown(ev: KeyboardEvent) {
  if (ev.key === 'Escape') {
    if (switchSourceOpen.value || bookmarksOpen.value || tocOpen.value || settingsOpen.value) {
      ev.preventDefault()
      switchSourceOpen.value = false
      bookmarksOpen.value = false
      tocOpen.value = false
      settingsOpen.value = false
      return
    }
    chromeVisible.value = true
    return
  }

  const target = ev.target as HTMLElement | null
  if (target && ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName)) return
  if (switchSourceOpen.value || tocOpen.value || settingsOpen.value || bookmarksOpen.value) return

  if (ev.key === 'ArrowRight' || ev.key === 'PageDown') {
    ev.preventDefault()
    void turnNext()
  } else if (ev.key === 'ArrowLeft' || ev.key === 'PageUp') {
    ev.preventDefault()
    void turnPrev()
  } else if (ev.key === ' ') {
    ev.preventDefault()
    void (ev.shiftKey ? turnPrev() : turnNext())
  } else if (ev.key === 't' || ev.key === 'T') {
    ev.preventDefault()
    tocOpen.value = true
  } else if (ev.key === 's' || ev.key === 'S') {
    ev.preventDefault()
    settingsOpen.value = true
  } else if (ev.key === 'b' || ev.key === 'B') {
    ev.preventDefault()
    void toggleBookmark()
  }
}

async function handleSourceSwitched(switched: BookshelfItemDto, candidate: SwitchCandidateDto) {
  switchSourceOpen.value = false
  const oldBookId = bookId.value
  const oldBookKey = bookKey.value
  const nextBookId = switched.bookId
  const preservedChapterIdx = Math.max(
    0,
    Number.isInteger(currentChapterIdx.value)
      ? currentChapterIdx.value
      : (switched.progressChapterIdx ?? 0),
  )

  // Block and cancel any pending progress sync for oldBookId immediately so
  // POST /api/bookshelf/progress can never re-insert the deleted old bookshelf row.
  if (nextBookId !== oldBookId) {
    switchingFromBookId = oldBookId
  }
  cancelPendingProgress(oldBookId)
  syncHint.value = ''

  if (auth.user?.id !== undefined) {
    await chapterCache.deleteBook(auth.user.id, oldBookKey)
    if (nextBookId !== oldBookId) {
      await chapterCache.deleteBook(
        auth.user.id,
        `${switched.type || resolvedType.value}:${nextBookId}`,
      )
    }
  }

  await bookshelf.load(true)

  currentSourceId.value = switched.sourceId ?? candidate.sourceId
  if (switched.name) bookTitle.value = switched.name
  if (switched.type) resolvedType.value = switched.type

  if (nextBookId !== oldBookId) {
    const nextQuery = buildSwitchedReaderQuery(
      route.query,
      switched,
      resolvedType.value,
      bookTitle.value,
      preservedChapterIdx,
    )
    try {
      await router.replace({
        name: 'reader',
        params: { bookId: String(nextBookId) },
        query: nextQuery,
      })
      if (route.params.bookId !== String(nextBookId)) {
        switchingFromBookId = null
      } else {
        syncHint.value = `已切换至「${candidate.sourceName}」`
      }
    } catch (e) {
      switchingFromBookId = null
      error.value = e instanceof Error ? e.message : '换源后跳转失败'
    }
    return
  }

  // Same bookId returned (no route param change -> watcher won't fire); reload chapters directly
  const activeRunGen = ++readerInitGen
  loading.value = true
  error.value = ''
  optionalNotice.value = ''
  try {
    const list = await api.listBookChapters(nextBookId)
    if (activeRunGen !== readerInitGen) return
    chapters.value = list
    if (list.length === 0) {
      chapterTitle.value = bookTitle.value || '在线书籍'
      paragraphs.value = ['换源成功，但新书源未返回章节目录。']
      return
    }
    const targetIdx = Math.min(Math.max(0, preservedChapterIdx), list.length - 1)
    await loadTextChapter(targetIdx)
    syncHint.value = `已切换至「${candidate.sourceName}」`
  } catch (e) {
    if (activeRunGen !== readerInitGen) return
    error.value = e instanceof Error ? e.message : '换源后加载目录失败'
  } finally {
    if (activeRunGen === readerInitGen) {
      loading.value = false
    }
  }
}

function handleVisibilityChange() {
  if (document.visibilityState === 'hidden') {
    void flushProgress(true)
  }
}

function handleBeforeUnload() {
  void flushProgress(true)
}

// ---------- Init ----------
function resolveInitialChapterIdx(totalChapters: number, shelfChapterIdx: number | undefined): number {
  const rawQueryChapter = route.query.chapter
  if (typeof rawQueryChapter === 'string' && rawQueryChapter.trim() !== '') {
    const queryChapter = Number(rawQueryChapter)
    if (Number.isInteger(queryChapter) && queryChapter >= 0) {
      return Math.min(queryChapter, totalChapters - 1)
    }
  }
  return Math.min(Math.max(0, shelfChapterIdx ?? 0), totalChapters - 1)
}

async function initReader() {
  const runGen = ++readerInitGen
  const activeBookId = bookId.value
  loading.value = true
  epubReady.value = false
  epubInitialCfi.value = null
  epubCfi.value = null
  epubActiveHref.value = null
  epubPct.value = 0
  error.value = ''
  optionalNotice.value = ''
  chapters.value = []
  paragraphs.value = []
  epubToc.value = []
  bookmarks.value = []

  if (!Number.isFinite(activeBookId) || activeBookId <= 0) {
    error.value = '无效的书籍 ID'
    loading.value = false
    return
  }

  // Load bookshelf metadata if missing so we can resume progress & title
  if (!bookshelf.loaded) {
    await bookshelf.load()
    if (runGen !== readerInitGen) return
  }
  const shelfItem = bookshelf.findByBookId(activeBookId)
  if (shelfItem) {
    if (!route.query.type) resolvedType.value = shelfItem.type
    if (!bookTitle.value) bookTitle.value = shelfItem.name
    currentSourceId.value = shelfItem.sourceId ?? null
    epubInitialCfi.value = shelfItem.progressCfi
    epubCfi.value = shelfItem.progressCfi
    epubPct.value = shelfItem.progressPct
  }

  void loadBookmarks()

  if (resolvedType.value === 'LOCAL_EPUB') {
    epubReady.value = true
    loading.value = false
    return
  }

  if (resolvedType.value === 'LOCAL_TXT') {
    try {
      const list = await api.listTxtChapters(activeBookId)
      if (runGen !== readerInitGen) return
      chapters.value = list.map((ch) => ({
        index: ch.index,
        title: ch.title,
        startLine: ch.startLine,
        endLine: ch.endLine,
      }))
      if (chapters.value.length === 0) {
        chapterTitle.value = bookTitle.value || '空白文档'
        paragraphs.value = ['未检测到可阅读的章节内容。']
        loading.value = false
        return
      }
      const startIdx = resolveInitialChapterIdx(chapters.value.length, shelfItem?.progressChapterIdx)
      await loadTextChapter(startIdx)
    } catch (e) {
      if (runGen !== readerInitGen) return
      error.value = e instanceof Error ? e.message : '加载 TXT 目录失败'
      loading.value = false
    }
    return
  }

  // ONLINE book reading (optional endpoints until app-api wiring)
  try {
    const detail = await api.getBookDetail(activeBookId).catch((err) => {
      if (isOptionalEndpointError(err)) return null
      throw err
    })
    if (runGen !== readerInitGen) return
    if (detail) {
      if (!bookTitle.value) bookTitle.value = detail.name
      if (detail.sourceId !== undefined && detail.sourceId !== null) {
        currentSourceId.value = detail.sourceId
      }
    }

    const list = await api.listBookChapters(activeBookId)
    if (runGen !== readerInitGen) return
    chapters.value = list
    if (chapters.value.length === 0) {
      chapterTitle.value = bookTitle.value || '在线书籍'
      paragraphs.value = ['暂未获取到章节目录。']
      loading.value = false
      return
    }
    const startIdx = resolveInitialChapterIdx(chapters.value.length, shelfItem?.progressChapterIdx)
    await loadTextChapter(startIdx)
  } catch (e) {
    if (runGen !== readerInitGen) return
    if (isOptionalEndpointError(e)) {
      optionalNotice.value =
        '在线书源阅读接口（GET /api/books/{id}/chapters）尚待 app-api 联调接入；当前可先体验本地 TXT / EPUB 完整阅读、目录虚拟滚动、离线缓存与主题排版。'
      chapterTitle.value = bookTitle.value || '在线书源阅读器（待联调）'
      paragraphs.value = [
        '本阅读器已就绪：纯文本安全渲染（零 v-html）、滚动/翻页双模式、虚拟滚动目录、IndexedDB 离线缓存及 N+1/N+2 后台预取均已接入。',
        '待 app-api 接入 /api/books/{id}/chapters 与 /api/books/{id}/chapters/{idx} 后即可直接阅读在线章节。',
      ]
    } else {
      error.value = e instanceof Error ? e.message : '打开在线书籍失败'
    }
    loading.value = false
  }
}

watch(
  () => [
    prefs.mode,
    prefs.fontFamily,
    prefs.fontSize,
    prefs.lineHeight,
    prefs.paragraphSpacing,
    prefs.pageWidth,
    prefs.textIndent,
  ],
  () => {
    if (!isEpub.value && prefs.mode === 'paged') {
      void nextTick(() => measurePagedLayout('keep'))
    }
  },
)

watch(
  () => pagedViewportRef.value,
  (el) => {
    pagedResizeObserver?.disconnect()
    if (el && typeof ResizeObserver !== 'undefined') {
      pagedResizeObserver = new ResizeObserver(() => measurePagedLayout('keep'))
      pagedResizeObserver.observe(el)
    }
  },
)

watch(
  () => route.params.bookId,
  () => {
    if (switchingFromBookId !== null && bookId.value !== switchingFromBookId) {
      cancelPendingProgress(switchingFromBookId)
      switchingFromBookId = null
    } else {
      void flushProgress()
    }
    resolvedType.value = normalizeType(route.query.type)
    bookTitle.value = typeof route.query.title === 'string' ? route.query.title : ''
    void initReader()
  },
)

onMounted(() => {
  window.addEventListener('keydown', handleKeydown)
  window.addEventListener('beforeunload', handleBeforeUnload)
  window.addEventListener('pagehide', handleBeforeUnload)
  document.addEventListener('visibilitychange', handleVisibilityChange)
  void initReader()
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleKeydown)
  window.removeEventListener('beforeunload', handleBeforeUnload)
  window.removeEventListener('pagehide', handleBeforeUnload)
  document.removeEventListener('visibilitychange', handleVisibilityChange)
  pagedResizeObserver?.disconnect()
  void flushProgress(true)
})
</script>

<template>
  <div class="reader-shell" :class="{ 'reader-dark': prefs.themeSpec.isDark }" :style="readerThemeVars">
    <!-- Auto-hiding top toolbar -->
    <Transition name="chrome-top">
      <header v-show="chromeVisible" class="reader-topbar">
        <div class="row" style="gap: 8px; flex-wrap: nowrap; min-width: 0">
          <button type="button" class="reader-icon-btn" aria-label="返回书架" @click="router.push('/bookshelf')">
            ← 书架
          </button>
          <div class="reader-book-meta">
            <div class="reader-book-title ellipsis">{{ bookTitle || (isEpub ? 'EPUB 阅读' : '阅读器') }}</div>
            <div class="reader-book-sub ellipsis">
              <template v-if="!isEpub && chapterTitle">{{ chapterTitle }}</template>
              <template v-else-if="isEpub">EPUB · {{ displayPct.toFixed(1) }}%</template>
              <span v-if="servedFromCache" class="cache-pill">离线缓存</span>
              <span v-if="syncHint" style="margin-left: 6px">{{ syncHint }}</span>
            </div>
          </div>
        </div>
        <div class="row" style="gap: 6px; flex-wrap: nowrap">
          <button
            v-if="resolvedType === 'ONLINE'"
            type="button"
            class="reader-icon-btn"
            title="一键换源"
            @click="switchSourceOpen = true"
          >
            换源
          </button>
          <button
            type="button"
            class="reader-icon-btn"
            :class="{ active: Boolean(currentBookmark) }"
            :disabled="bookmarkBusy"
            title="书签 (B)"
            @click="toggleBookmark"
          >
            {{ currentBookmark ? '★' : '☆' }}
          </button>
          <button
            type="button"
            class="reader-icon-btn"
            title="书签列表"
            @click="bookmarksOpen = true"
          >
            书签
          </button>
          <button
            type="button"
            class="reader-icon-btn"
            title="目录 (T)"
            @click="tocOpen = true"
          >
            目录
          </button>
          <button
            type="button"
            class="reader-icon-btn"
            title="设置 (S)"
            @click="settingsOpen = true"
          >
            设置
          </button>
        </div>
      </header>
    </Transition>

    <!-- Main reading surface -->
    <main class="reader-body">
      <div v-if="optionalNotice" style="max-width: 760px; margin: 16px auto 0; padding: 0 16px">
        <StatusBanner kind="warning" title="待联调接口提示" :message="optionalNotice" />
      </div>
      <div v-if="error" style="max-width: 760px; margin: 16px auto 0; padding: 0 16px">
        <StatusBanner kind="error" title="加载错误" :message="error" />
      </div>

      <!-- EPUB pane -->
      <EpubReaderPane
        v-if="isEpub && epubReady"
        ref="epubPaneRef"
        :book-id="bookId"
        :initial-cfi="epubInitialCfi"
        @relocate="handleEpubRelocate"
        @toc-loaded="(toc) => (epubToc = toc)"
        @toggle-chrome="toggleChrome"
        @keydown="handleKeydown"
      />

      <!-- Text reader: Paged mode -->
      <div v-else-if="prefs.mode === 'paged'" ref="pagedViewportRef" class="reader-paged-viewport">
        <div v-if="loading" class="reader-skeleton">
          <div class="skeleton-line" style="width: 48%; height: 26px" />
          <div class="skeleton-line" />
          <div class="skeleton-line" />
          <div class="skeleton-line" style="width: 86%" />
          <div class="skeleton-line" />
        </div>
        <article
          v-else
          ref="pagedContentRef"
          class="reader-paged-columns"
          :style="pagedColumnStyle"
        >
          <h2 class="reader-chapter-heading">{{ chapterTitle }}</h2>
          <p v-for="(para, i) in displayParagraphs" :key="i" class="reader-paragraph">{{ para }}</p>
        </article>

        <!-- Left / Center / Right tap zones -->
        <button
          type="button"
          class="tap-zone tap-left"
          aria-label="上一页"
          @click="handleTextTapZone('left')"
        />
        <button
          type="button"
          class="tap-zone tap-center"
          aria-label="显隐工具栏"
          @click="handleTextTapZone('center')"
        />
        <button
          type="button"
          class="tap-zone tap-right"
          aria-label="下一页"
          @click="handleTextTapZone('right')"
        />

        <div class="reader-mini-footer">
          <span class="ellipsis">{{ chapterTitle }}</span>
          <span style="white-space: nowrap">
            {{ currentPage + 1 }} / {{ totalPages }} 页 · {{ displayPct.toFixed(1) }}%
          </span>
        </div>
      </div>

      <!-- Text reader: Scroll mode -->
      <div
        v-else
        ref="scrollContainerRef"
        class="reader-scroll-container"
        @click="handleScrollAreaClick"
      >
        <div v-if="loading" class="reader-skeleton">
          <div class="skeleton-line" style="width: 48%; height: 26px" />
          <div class="skeleton-line" />
          <div class="skeleton-line" />
          <div class="skeleton-line" style="width: 86%" />
          <div class="skeleton-line" />
        </div>
        <article v-else class="reader-article">
          <h2 class="reader-chapter-heading">{{ chapterTitle }}</h2>
          <p v-for="(para, i) in displayParagraphs" :key="i" class="reader-paragraph">{{ para }}</p>

          <div v-if="chapters.length > 0" class="reader-chapter-nav" @click.stop>
            <button
              type="button"
              class="reader-nav-btn"
              :disabled="currentChapterIdx <= 0"
              @click="loadTextChapter(currentChapterIdx - 1)"
            >
              上一章
            </button>
            <button type="button" class="reader-nav-btn" @click="tocOpen = true">
              目录（{{ currentChapterIdx + 1 }} / {{ chapters.length }}）
            </button>
            <button
              type="button"
              class="reader-nav-btn"
              :disabled="currentChapterIdx >= chapters.length - 1"
              @click="loadTextChapter(currentChapterIdx + 1)"
            >
              下一章
            </button>
          </div>
        </article>
      </div>
    </main>

    <!-- Auto-hiding bottom bar -->
    <Transition name="chrome-bottom">
      <footer v-show="chromeVisible && !isEpub && chapters.length > 0" class="reader-bottombar">
        <button
          type="button"
          class="reader-icon-btn"
          :disabled="currentChapterIdx <= 0"
          @click="loadTextChapter(currentChapterIdx - 1)"
        >
          上一章
        </button>
        <div class="reader-progress-slider">
          <input
            type="range"
            :min="0"
            :max="Math.max(0, chapters.length - 1)"
            :value="currentChapterIdx"
            aria-label="章节进度"
            @change="loadTextChapter(Number(($event.target as HTMLInputElement).value))"
          />
          <span style="font-size: 0.78rem; white-space: nowrap">
            {{ currentChapterIdx + 1 }} / {{ chapters.length }} · {{ displayPct.toFixed(1) }}%
          </span>
        </div>
        <button
          type="button"
          class="reader-icon-btn"
          :disabled="currentChapterIdx >= chapters.length - 1"
          @click="loadTextChapter(currentChapterIdx + 1)"
        >
          下一章
        </button>
      </footer>
    </Transition>

    <!-- Virtual-scrolled TOC drawer (smooth for 5,000+ chapters) -->
    <VirtualTocDrawer
      :open="tocOpen"
      :title="bookTitle || '目录'"
      :items="tocItems"
      :active-index="currentChapterIdx"
      :active-href="epubActiveHref"
      :dark="prefs.themeSpec.isDark"
      @close="tocOpen = false"
      @select="handleTocSelect"
    />

    <!-- Typography & Theme Settings Sheet -->
    <ReaderSettingsSheet :open="settingsOpen" :is-epub="isEpub" @close="settingsOpen = false" />

    <!-- Switch Source Modal (Online books) -->
    <SwitchSourceModal
      :open="switchSourceOpen"
      :book-id="bookId"
      :book-title="bookTitle"
      :current-source-id="currentSourceId"
      @close="switchSourceOpen = false"
      @switched="handleSourceSwitched"
    />

    <!-- Bookmarks Drawer -->
    <Teleport to="body">
      <Transition name="drawer-fade">
        <div v-if="bookmarksOpen" class="drawer-backdrop" @click.self="bookmarksOpen = false">
          <aside
            class="toc-drawer"
            :class="{ 'toc-drawer-dark': prefs.themeSpec.isDark }"
            role="dialog"
            aria-modal="true"
            aria-label="书签列表"
          >
            <div class="toc-drawer-header">
              <h3 class="toc-title">书签（{{ bookmarks.length }}）</h3>
              <button type="button" class="btn-icon" aria-label="关闭书签" @click="bookmarksOpen = false">×</button>
            </div>
            <div style="padding: 12px 16px; display: flex; flex-direction: column; gap: 10px; overflow-y: auto; flex: 1">
              <button type="button" :disabled="bookmarkBusy || bookmarksUnsupported" @click="toggleBookmark">
                {{ currentBookmark ? '移除当前位置书签' : '添加当前位置书签' }}
              </button>
              <StatusBanner v-if="bookmarkNotice" kind="warning" :message="bookmarkNotice" />
              <p v-if="bookmarks.length === 0 && !bookmarkNotice" class="muted" style="font-size: 0.9rem">
                暂无书签，点击右上角 ☆ 或按快捷键 B 添加书签。
              </p>
              <div
                v-for="bm in bookmarks"
                :key="bm.id"
                class="bookmark-item"
              >
                <button type="button" class="bookmark-jump" @click="jumpToBookmark(bm)">
                  <div class="bookmark-excerpt">{{ bm.excerpt || bm.locator }}</div>
                  <div class="muted" style="font-size: 0.76rem">
                    第 {{ bm.chapterIdx + 1 }} 章 · {{ formatDateTime(bm.createdAt) }}
                  </div>
                </button>
                <button type="button" class="btn-ghost btn-xs" @click="removeBookmark(bm)">删除</button>
              </div>
            </div>
          </aside>
        </div>
      </Transition>
    </Teleport>
  </div>
</template>
