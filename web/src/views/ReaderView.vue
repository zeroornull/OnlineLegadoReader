<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  api,
  isOptionalEndpointError,
  type ArchiveBookResponse,
  type BookmarkDto,
  type BookshelfItemDto,
  type BookType,
  type ChapterMetaDto,
  type HighlightColor,
  type HighlightDto,
  type SwitchCandidateDto,
} from '../api/client'
import ArchiveBookModal from '../components/ArchiveBookModal.vue'
import EpubReaderPane from '../components/EpubReaderPane.vue'
import OfflineCacheModal from '../components/OfflineCacheModal.vue'
import ReaderSettingsSheet from '../components/ReaderSettingsSheet.vue'
import StatusBanner from '../components/StatusBanner.vue'
import SwitchSourceModal from '../components/SwitchSourceModal.vue'
import VirtualTocDrawer, { type TocDrawerItem } from '../components/VirtualTocDrawer.vue'
import { useScrollLock } from '../composables/useScrollLock'
import { TTS_RATES, useTtsReader, type TtsRate } from '../composables/useTtsReader'
import type { FlattenedTocEntry, FoliateRelocateDetail } from '../reader/foliateAdapter'
import { chapterCache } from '../services/chapterCache'
import { useAuthStore } from '../stores/auth'
import { useBookshelfStore } from '../stores/bookshelf'
import { useReaderPrefsStore } from '../stores/readerPrefs'
import {
  downloadAnnotationsFile,
  exportAnnotationsToMarkdown,
  exportAnnotationsToTxt,
  HIGHLIGHT_COLOR_LABELS,
  HIGHLIGHT_COLORS,
  normalizeHighlightColor,
} from '../utils/exportAnnotations'
import {
  buildSwitchedReaderQuery,
  formatDateTime,
  formatFallbackBadge,
  splitParagraphs,
  stripLeadingDuplicateHeading,
  type FallbackBadgeInput,
} from '../utils/format'
import { computePagedInnerWidth, detectSwipeDirection } from '../utils/mobile'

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
const archiveOpen = ref(false)
const cacheOpen = ref(false)
const moreMenuOpen = ref(false)
const currentSourceId = ref<number | null>(null)
useScrollLock(computed(() => Boolean(bookmarksOpen.value || moreMenuOpen.value)))

// Text reader state (LOCAL_TXT & ONLINE)
const chapters = ref<ChapterMetaDto[]>([])
const currentChapterIdx = ref(0)
const chapterTitle = ref('')
const chapterFallback = ref<FallbackBadgeInput | null>(null)
const fallbackBadgeLabel = computed(() =>
  resolvedType.value === 'ONLINE' ? formatFallbackBadge(chapterFallback.value) : null,
)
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

// Bookmarks & Highlights drawer state
const drawerTab = ref<'bookmarks' | 'highlights'>('bookmarks')
const bookmarks = ref<BookmarkDto[]>([])
const bookmarksUnsupported = ref(false)
const bookmarkNotice = ref('')
const bookmarkBusy = ref(false)

const highlights = ref<HighlightDto[]>([])
const highlightsUnsupported = ref(false)
const highlightNotice = ref('')
const highlightBusy = ref(false)
const exportNotice = ref('')

// Create highlight form state
const newHighlightColor = ref<HighlightColor>('amber')
const newHighlightParagraphIdx = ref(0)
const newHighlightSelection = ref('')
const newHighlightNote = ref('')

// Inline edit highlight state
const editingHighlightId = ref<number | null>(null)
const editingHighlightColor = ref<HighlightColor>('amber')
const editingHighlightNote = ref('')

// TTS Read-Aloud state
const ttsPanelOpen = ref(false)
const paragraphEls = new Map<number, HTMLElement>()

const tts = useTtsReader({
  getParagraphs: () => displayParagraphs.value,
  onParagraphChange: (idx) => {
    void nextTick(() => {
      if (prefs.mode !== 'scroll') return
      const el = paragraphEls.get(idx)
      el?.scrollIntoView({ behavior: 'smooth', block: 'center' })
    })
  },
})

function setParagraphRef(idx: number, el: unknown) {
  if (el instanceof HTMLElement) {
    paragraphEls.set(idx, el)
  } else {
    paragraphEls.delete(idx)
  }
}

function toggleTtsPanel() {
  ttsPanelOpen.value = !ttsPanelOpen.value
}

function closeAndStopTts() {
  tts.stop()
  ttsPanelOpen.value = false
}

function handleTtsRateChange(ev: Event) {
  const val = Number((ev.target as HTMLSelectElement).value) as TtsRate
  if (TTS_RATES.includes(val)) {
    tts.setRate(val)
  }
}

function handleTtsVoiceChange(ev: Event) {
  tts.setVoiceUri((ev.target as HTMLSelectElement).value)
}

// Highlight CSS class lookup for currently displayed chapter
const chapterHighlightMap = computed(() => {
  const map = new Map<number, HighlightColor>()
  if (isEpub.value) return map
  const prefix = `ch:${currentChapterIdx.value}:p:`
  for (const hl of highlights.value) {
    if (hl.chapterIdx !== currentChapterIdx.value) continue
    if (!hl.startLocator.startsWith(prefix)) continue
    const rawIdx = Number(hl.startLocator.slice(prefix.length))
    if (Number.isInteger(rawIdx) && rawIdx >= 0 && !map.has(rawIdx)) {
      map.set(rawIdx, normalizeHighlightColor(hl.color))
    }
  }
  return map
})

function paragraphClasses(idx: number): Record<string, boolean> {
  const hlColor = chapterHighlightMap.value.get(idx)
  return {
    'reader-paragraph-speaking': tts.currentIndex.value === idx,
    ...(hlColor ? { [`reader-paragraph-hl-${hlColor}`]: true } : {}),
  }
}

// Reading duration heartbeat state
const HEARTBEAT_BATCH_SECONDS = 30
let heartbeatTimer: ReturnType<typeof setInterval> | null = null
let heartbeatUnavailable = false
let heartbeatBookId: number | null = null
let heartbeatSeconds = 0
let heartbeatChapters = 0
let heartbeatChars = 0
let chapterLoadedOnceForBookId: number | null = null
const finishedChapters = new Set<string>()

function currentChapterCharCount(): number {
  let count = 0
  for (let i = 0; i < displayParagraphs.value.length; i += 1) {
    count += displayParagraphs.value[i]?.length ?? 0
  }
  return count
}

function resetHeartbeatState(nextBookId: number | null) {
  heartbeatBookId = nextBookId
  heartbeatSeconds = 0
  heartbeatChapters = 0
  heartbeatChars = 0
  chapterLoadedOnceForBookId = null
  finishedChapters.clear()
}

async function flushHeartbeat(useKeepalive = false) {
  if (heartbeatUnavailable || !auth.isAuthenticated) return
  const targetBookId = heartbeatBookId ?? bookId.value
  if (!Number.isFinite(targetBookId) || targetBookId <= 0) return
  if (switchingFromBookId !== null && switchingFromBookId === targetBookId) {
    heartbeatSeconds = 0
    heartbeatChapters = 0
    heartbeatChars = 0
    return
  }

  const deltaSeconds = Math.round(heartbeatSeconds)
  const deltaChapters = Math.round(heartbeatChapters)
  const deltaChars = Math.round(heartbeatChars)
  if (deltaSeconds <= 0 && deltaChapters <= 0 && deltaChars <= 0) return

  heartbeatSeconds = 0
  heartbeatChapters = 0
  heartbeatChars = 0

  const payload = {
    bookId: targetBookId,
    deltaSeconds,
    ...(deltaChapters > 0 ? { deltaChapters } : {}),
    ...(deltaChars > 0 ? { deltaChars } : {}),
  }

  if (useKeepalive) {
    api.sendReadingHeartbeatKeepalive(payload)
    return
  }

  try {
    await api.sendReadingHeartbeat(payload)
  } catch (e) {
    if (isOptionalEndpointError(e)) {
      heartbeatUnavailable = true
    }
    // Never spam console errors for best-effort stats heartbeats
  }
}

function startHeartbeatLoop() {
  if (heartbeatTimer) return
  heartbeatTimer = setInterval(() => {
    if (typeof document !== 'undefined' && document.visibilityState !== 'visible') return
    if (!auth.isAuthenticated || loading.value || error.value) return
    const activeId = bookId.value
    if (!Number.isFinite(activeId) || activeId <= 0) return
    if (heartbeatBookId !== activeId) {
      heartbeatBookId = activeId
    }
    heartbeatSeconds += 1
    if (heartbeatSeconds >= HEARTBEAT_BATCH_SECONDS) {
      void flushHeartbeat(false)
    }
  }, 1000)
}

function stopHeartbeatLoop() {
  if (heartbeatTimer) {
    clearInterval(heartbeatTimer)
    heartbeatTimer = null
  }
}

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
async function fetchChapterFromNetwork(idx: number): Promise<{
  title: string
  content: string
  paragraphs?: string[]
  fallbackUsed?: boolean
  fallbackSourceName?: string | null
  fallbackReason?: string | null
  originalSourceName?: string | null
}> {
  if (resolvedType.value === 'LOCAL_TXT') {
    const res = await api.getTxtChapter(bookId.value, idx)
    return { title: res.title, content: res.content }
  }
  const res = await api.getBookChapter(bookId.value, idx, { fallback: prefs.silentFallback })
  return {
    title: res.title,
    content: res.content,
    paragraphs: res.paragraphs,
    fallbackUsed: res.fallbackUsed,
    fallbackSourceName: res.fallbackSourceName,
    fallbackReason: res.fallbackReason,
    originalSourceName: res.originalSourceName,
  }
}

async function loadTextChapter(idx: number, opts: { goToLastPage?: boolean } = {}) {
  if (chapters.value.length > 0 && (idx < 0 || idx >= chapters.value.length)) return
  const activeBookId = bookId.value
  const activeRunGen = readerInitGen
  if (pendingProgress && pendingProgress.bookId === activeBookId) {
    void flushProgress()
  }

  // Track chapter finish and stop TTS cleanly when moving to another chapter
  if (chapterLoadedOnceForBookId === activeBookId && currentChapterIdx.value !== idx) {
    const prevKey = `${activeBookId}:${currentChapterIdx.value}`
    if (!finishedChapters.has(prevKey)) {
      finishedChapters.add(prevKey)
      heartbeatChapters += 1
      heartbeatChars += currentChapterCharCount()
    }
    void flushHeartbeat(false)
  }
  if (tts.isActive.value || currentChapterIdx.value !== idx) {
    tts.stop()
  }
  paragraphEls.clear()

  error.value = ''
  servedFromCache.value = false
  chapterFallback.value = null
  const userId = auth.user?.id
  const activeBookKey = bookKey.value
  const rawCached = userId !== undefined ? await chapterCache.get(userId, activeBookKey, idx) : null
  // When silent fallback is disabled, never serve a cached fallback entry inconsistently.
  const cached =
    rawCached && !(resolvedType.value === 'ONLINE' && !prefs.silentFallback && rawCached.fallbackUsed)
      ? rawCached
      : null
  if (activeRunGen !== readerInitGen || bookId.value !== activeBookId || switchingFromBookId === activeBookId) {
    return
  }

  if (cached) {
    currentChapterIdx.value = idx
    chapterTitle.value = cached.title
    paragraphs.value = cached.paragraphs
    servedFromCache.value = true
    chapterFallback.value =
      resolvedType.value === 'ONLINE' && cached.fallbackUsed
        ? {
            fallbackUsed: cached.fallbackUsed,
            fallbackSourceName: cached.fallbackSourceName,
            fallbackReason: cached.fallbackReason,
            originalSourceName: cached.originalSourceName,
          }
        : null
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
      const fallbackMeta =
        resolvedType.value === 'ONLINE' && fetched.fallbackUsed
          ? {
              fallbackUsed: true,
              fallbackSourceName: fetched.fallbackSourceName ?? null,
              fallbackReason: fetched.fallbackReason ?? null,
              originalSourceName: fetched.originalSourceName ?? null,
            }
          : undefined
      currentChapterIdx.value = idx
      chapterTitle.value = fetched.title
      paragraphs.value = paras
      servedFromCache.value = false
      chapterFallback.value = fallbackMeta ?? null
      if (userId !== undefined && auth.user?.id === userId) {
        await chapterCache.put(userId, activeBookKey, idx, fetched.title, paras, fallbackMeta)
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
  chapterLoadedOnceForBookId = activeBookId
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

  let horizontalPadding = 32
  if (typeof window !== 'undefined' && typeof window.getComputedStyle === 'function') {
    const cs = window.getComputedStyle(vp)
    const padL = Number.parseFloat(cs.paddingLeft)
    const padR = Number.parseFloat(cs.paddingRight)
    if (Number.isFinite(padL) && Number.isFinite(padR)) {
      horizontalPadding = padL + padR
    }
  }
  const innerWidth = computePagedInnerWidth(vp.clientWidth, horizontalPadding, prefs.pageWidth, 220)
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

function isInteractiveTarget(target: EventTarget | null): boolean {
  if (!(target instanceof Element)) return false
  return Boolean(target.closest('a, button, input, select, textarea, label, [role="button"]'))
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

let swipeStartX: number | null = null
let swipeStartY: number | null = null
let swipeStartAt = 0
let lastSwipeHandledAt = 0

function handlePagedTouchStart(ev: TouchEvent) {
  if (ev.touches.length !== 1 || isInteractiveTarget(ev.target)) {
    swipeStartX = null
    swipeStartY = null
    return
  }
  const touch = ev.touches[0]
  if (!touch) return
  swipeStartX = touch.clientX
  swipeStartY = touch.clientY
  swipeStartAt = Date.now()
}

function handlePagedTouchEnd(ev: TouchEvent) {
  if (swipeStartX === null || swipeStartY === null) return
  const touch = ev.changedTouches[0]
  const startX = swipeStartX
  const startY = swipeStartY
  const startedAt = swipeStartAt
  swipeStartX = null
  swipeStartY = null
  if (!touch) return
  const selection = window.getSelection()?.toString() ?? ''
  if (selection.length > 0) return
  const dir = detectSwipeDirection(
    touch.clientX - startX,
    touch.clientY - startY,
    Date.now() - startedAt,
  )
  if (dir === 'left') {
    lastSwipeHandledAt = Date.now()
    void turnNext()
  } else if (dir === 'right') {
    lastSwipeHandledAt = Date.now()
    void turnPrev()
  }
}

function handlePagedStageClick(ev: MouseEvent) {
  if (Date.now() - lastSwipeHandledAt < 350) return
  if (isInteractiveTarget(ev.target)) return
  const selection = window.getSelection()?.toString() ?? ''
  if (selection.length > 0) return
  const el = ev.currentTarget as HTMLElement | null
  if (!el) return
  const rect = el.getBoundingClientRect()
  if (rect.width <= 0) return
  const ratio = (ev.clientX - rect.left) / rect.width
  if (ratio < 0.3) {
    handleTextTapZone('left')
  } else if (ratio > 0.7) {
    handleTextTapZone('right')
  } else {
    handleTextTapZone('center')
  }
}

function handleScrollAreaClick(ev: MouseEvent) {
  if (isInteractiveTarget(ev.target)) return
  const selection = window.getSelection()?.toString() ?? ''
  if (selection.length > 0) return
  toggleChrome()
}

function runMoreAction(action: 'cache' | 'archive' | 'switch' | 'tts' | 'annotations' | 'toc' | 'settings') {
  moreMenuOpen.value = false
  if (action === 'cache') cacheOpen.value = true
  else if (action === 'archive') archiveOpen.value = true
  else if (action === 'switch') switchSourceOpen.value = true
  else if (action === 'tts') ttsPanelOpen.value = true
  else if (action === 'annotations') openAnnotationsDrawer(drawerTab.value)
  else if (action === 'toc') tocOpen.value = true
  else if (action === 'settings') settingsOpen.value = true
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

// ---------- Bookmarks, Highlights & Export ----------
function openAnnotationsDrawer(initialTab: 'bookmarks' | 'highlights' = 'bookmarks') {
  const selection = window.getSelection()?.toString().trim() ?? ''
  newHighlightSelection.value = selection.slice(0, 600)
  if (!isEpub.value && displayParagraphs.value.length > 0) {
    const preferredIdx = tts.currentIndex.value ?? 0
    newHighlightParagraphIdx.value = Math.min(preferredIdx, displayParagraphs.value.length - 1)
  } else {
    newHighlightParagraphIdx.value = 0
  }
  exportNotice.value = ''
  drawerTab.value = initialTab
  bookmarksOpen.value = true
}

function captureCurrentSelection() {
  const selection = window.getSelection()?.toString().trim() ?? ''
  if (selection) {
    newHighlightSelection.value = selection.slice(0, 600)
    highlightNotice.value = ''
  } else {
    newHighlightSelection.value = ''
    highlightNotice.value = '当前未选中正文文本，将使用上方所选段落作为高亮摘录。'
  }
}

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

async function loadHighlights() {
  highlightsUnsupported.value = false
  highlightNotice.value = ''
  try {
    highlights.value = await api.listHighlights(bookId.value)
  } catch (e) {
    if (isOptionalEndpointError(e)) {
      highlightsUnsupported.value = true
      highlightNotice.value = '后端尚未启用高亮与笔记接口（/api/books/{id}/highlights），待 app-api 联调后自动支持云端同步。'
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
      openAnnotationsDrawer('bookmarks')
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

const newHighlightPreview = computed(() => {
  if (newHighlightSelection.value.trim()) return newHighlightSelection.value.trim()
  if (isEpub.value) return `EPUB 进度 ${epubPct.value.toFixed(1)}%`
  const idx = Math.max(0, Math.min(displayParagraphs.value.length - 1, newHighlightParagraphIdx.value))
  return (displayParagraphs.value[idx] ?? chapterTitle.value ?? '').trim()
})

async function createHighlight() {
  if (highlightBusy.value || highlightsUnsupported.value) return
  const excerpt = newHighlightPreview.value.slice(0, 600)
  if (!excerpt) {
    highlightNotice.value = '暂无可高亮的正文内容。'
    return
  }
  highlightBusy.value = true
  highlightNotice.value = ''
  const locator = isEpub.value
    ? currentLocator.value
    : `ch:${currentChapterIdx.value}:p:${Math.max(0, newHighlightParagraphIdx.value)}`
  try {
    const created = await api.createHighlight(bookId.value, {
      chapterIdx: currentChapterIdx.value,
      startLocator: locator,
      endLocator: locator,
      excerpt,
      note: newHighlightNote.value.trim() || null,
      color: newHighlightColor.value,
    })
    highlights.value = [created, ...highlights.value]
    newHighlightNote.value = ''
    newHighlightSelection.value = ''
    syncHint.value = '已添加高亮'
  } catch (e) {
    if (isOptionalEndpointError(e)) {
      highlightsUnsupported.value = true
      highlightNotice.value = '高亮接口（POST /api/books/{id}/highlights）待 app-api 联调后生效。'
    } else {
      highlightNotice.value = e instanceof Error ? e.message : '添加高亮失败'
    }
  } finally {
    highlightBusy.value = false
  }
}

function startEditHighlight(hl: HighlightDto) {
  editingHighlightId.value = hl.id
  editingHighlightColor.value = normalizeHighlightColor(hl.color)
  editingHighlightNote.value = hl.note ?? ''
}

function cancelEditHighlight() {
  editingHighlightId.value = null
  editingHighlightNote.value = ''
}

async function saveHighlightEdit(hl: HighlightDto) {
  if (highlightBusy.value) return
  highlightBusy.value = true
  highlightNotice.value = ''
  try {
    const updated = await api.updateHighlight(hl.id, {
      color: editingHighlightColor.value,
      note: editingHighlightNote.value.trim() || null,
    })
    highlights.value = highlights.value.map((item) => (item.id === hl.id ? updated : item))
    editingHighlightId.value = null
    editingHighlightNote.value = ''
  } catch (e) {
    if (isOptionalEndpointError(e)) {
      highlightsUnsupported.value = true
      highlightNotice.value = '高亮更新接口（PATCH /api/highlights/{id}）待 app-api 联调后生效。'
    } else {
      highlightNotice.value = e instanceof Error ? e.message : '更新高亮失败'
    }
  } finally {
    highlightBusy.value = false
  }
}

async function removeHighlight(hl: HighlightDto) {
  highlightNotice.value = ''
  try {
    await api.deleteHighlight(hl.id)
    highlights.value = highlights.value.filter((item) => item.id !== hl.id)
    if (editingHighlightId.value === hl.id) cancelEditHighlight()
  } catch (e) {
    if (isOptionalEndpointError(e)) {
      highlightsUnsupported.value = true
      highlightNotice.value = '高亮删除接口（DELETE /api/highlights/{id}）待 app-api 联调后生效。'
    } else {
      highlightNotice.value = e instanceof Error ? e.message : '删除高亮失败'
    }
  }
}

function jumpToHighlight(hl: HighlightDto) {
  bookmarksOpen.value = false
  if (isEpub.value) {
    void epubPaneRef.value?.goTo(hl.startLocator)
    return
  }
  const match = /^ch:\d+:p:(\d+)$/.exec(hl.startLocator)
  const targetPara = match ? Number(match[1]) : null
  const scrollToTarget = () => {
    if (targetPara === null || prefs.mode !== 'scroll') return
    void nextTick(() => {
      paragraphEls.get(targetPara)?.scrollIntoView({ behavior: 'smooth', block: 'center' })
    })
  }
  if (hl.chapterIdx !== currentChapterIdx.value) {
    void loadTextChapter(hl.chapterIdx).then(scrollToTarget)
  } else {
    scrollToTarget()
  }
}

function exportBookAnnotations(ext: 'md' | 'txt') {
  const shelfItem = bookshelf.findByBookId(bookId.value)
  const chapterTitles: Record<number, string> = {}
  for (const ch of chapters.value) {
    chapterTitles[ch.index] = ch.title
  }
  const payload = {
    bookTitle: bookTitle.value || shelfItem?.name || `书籍-${bookId.value}`,
    author: shelfItem?.author ?? null,
    bookmarks: bookmarks.value,
    highlights: highlights.value,
    chapterTitles,
  }
  const content =
    ext === 'md'
      ? exportAnnotationsToMarkdown(payload)
      : exportAnnotationsToTxt(payload)
  const filename = downloadAnnotationsFile(content, payload.bookTitle, ext)
  exportNotice.value = `已导出：${filename}`
}

// ---------- Keyboard Shortcuts ----------
function handleKeydown(ev: KeyboardEvent) {
  // Export and cache modals manage their own Escape behavior
  if (archiveOpen.value || cacheOpen.value) return
  if (ev.key === 'Escape') {
    if (moreMenuOpen.value || switchSourceOpen.value || bookmarksOpen.value || tocOpen.value || settingsOpen.value) {
      ev.preventDefault()
      moreMenuOpen.value = false
      switchSourceOpen.value = false
      bookmarksOpen.value = false
      tocOpen.value = false
      settingsOpen.value = false
      cancelEditHighlight()
      return
    }
    chromeVisible.value = true
    return
  }

  const target = ev.target as HTMLElement | null
  if (target && ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName)) return
  if (moreMenuOpen.value || switchSourceOpen.value || tocOpen.value || settingsOpen.value || bookmarksOpen.value) return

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
  chapterFallback.value = null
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
  chapterLoadedOnceForBookId = null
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

function handleBookArchived(_result: ArchiveBookResponse) {
  void bookshelf.load(true)
}

function openCacheFromToc() {
  tocOpen.value = false
  cacheOpen.value = true
}

function handleVisibilityChange() {
  if (document.visibilityState === 'hidden') {
    void flushProgress(true)
    void flushHeartbeat(true)
  }
}

function handleBeforeUnload() {
  void flushProgress(true)
  void flushHeartbeat(true)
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
  chapterFallback.value = null
  archiveOpen.value = false
  cacheOpen.value = false
  moreMenuOpen.value = false
  chapters.value = []
  paragraphs.value = []
  epubToc.value = []
  bookmarks.value = []
  highlights.value = []
  cancelEditHighlight()
  tts.stop()
  paragraphEls.clear()
  resetHeartbeatState(Number.isFinite(activeBookId) && activeBookId > 0 ? activeBookId : null)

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
  void loadHighlights()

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
    prefs.wenkaiStatus,
    prefs.customFontVersion,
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
  () => prefs.silentFallback,
  (enabled) => {
    if (resolvedType.value !== 'ONLINE' || loading.value || chapters.value.length === 0) return
    if ((!enabled && chapterFallback.value?.fallbackUsed) || (enabled && Boolean(error.value))) {
      void loadTextChapter(currentChapterIdx.value)
    }
  },
)

watch(
  () => auth.isAuthenticated,
  (isAuth) => {
    if (!isAuth) {
      tts.stop()
      ttsPanelOpen.value = false
      stopHeartbeatLoop()
    }
  },
)

watch(
  () => route.params.bookId,
  () => {
    if (switchingFromBookId !== null && bookId.value !== switchingFromBookId) {
      cancelPendingProgress(switchingFromBookId)
      heartbeatSeconds = 0
      heartbeatChapters = 0
      heartbeatChars = 0
      switchingFromBookId = null
    } else {
      void flushProgress()
      void flushHeartbeat(false)
    }
    tts.stop()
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
  startHeartbeatLoop()
  void initReader()
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleKeydown)
  window.removeEventListener('beforeunload', handleBeforeUnload)
  window.removeEventListener('pagehide', handleBeforeUnload)
  document.removeEventListener('visibilitychange', handleVisibilityChange)
  pagedResizeObserver?.disconnect()
  stopHeartbeatLoop()
  tts.stop()
  void flushProgress(true)
  void flushHeartbeat(true)
})
</script>

<template>
  <div class="reader-shell" :class="{ 'reader-dark': prefs.themeSpec.isDark }" :style="readerThemeVars">
    <!-- Auto-hiding top toolbar -->
    <Transition name="chrome-top">
      <header v-show="chromeVisible" class="reader-topbar">
        <div class="row reader-topbar-left" style="gap: 8px; flex-wrap: nowrap; min-width: 0">
          <button type="button" class="reader-icon-btn reader-back-btn" aria-label="返回书架" @click="router.push('/bookshelf')">
            <span aria-hidden="true">←</span>
            <span class="reader-back-label">书架</span>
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
        <div class="row reader-topbar-actions reader-topbar-actions-desktop">
          <button
            v-if="resolvedType === 'ONLINE'"
            type="button"
            class="reader-icon-btn"
            title="离线缓存章节"
            @click="cacheOpen = true"
          >
            缓存
          </button>
          <button
            v-if="resolvedType === 'ONLINE'"
            type="button"
            class="reader-icon-btn"
            title="导出为本地 EPUB / TXT"
            @click="archiveOpen = true"
          >
            导出
          </button>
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
            v-if="!isEpub"
            type="button"
            class="reader-icon-btn"
            :class="{ active: ttsPanelOpen || tts.isActive.value }"
            title="语音朗读 (TTS)"
            @click="toggleTtsPanel"
          >
            {{ tts.isPlaying.value ? '朗读中' : '朗读' }}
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
            title="书签、高亮与笔记"
            @click="openAnnotationsDrawer(drawerTab)"
          >
            标注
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
        <div class="row reader-topbar-actions-mobile">
          <button
            type="button"
            class="reader-icon-btn reader-compact-icon-btn"
            :class="{ active: Boolean(currentBookmark) }"
            :disabled="bookmarkBusy"
            :aria-label="currentBookmark ? '移除书签' : '添加书签'"
            @click="toggleBookmark"
          >
            {{ currentBookmark ? '★' : '☆' }}
          </button>
          <button
            type="button"
            class="reader-icon-btn reader-compact-icon-btn"
            :class="{ active: moreMenuOpen || tts.isActive.value }"
            aria-label="更多阅读操作"
            :aria-expanded="moreMenuOpen"
            @click="moreMenuOpen = true"
          >
            ⋯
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
        <div v-if="!loading && fallbackBadgeLabel" class="reader-fallback-wrap reader-fallback-paged" @click.stop>
          <button
            type="button"
            class="reader-fallback-badge"
            :title="chapterFallback?.fallbackReason || '点击打开换源，可永久切换至备用书源'"
            @click="switchSourceOpen = true"
          >
            {{ fallbackBadgeLabel }}
          </button>
        </div>
        <div
          class="reader-paged-stage"
          @click="handlePagedStageClick"
          @touchstart.passive="handlePagedTouchStart"
          @touchend.passive="handlePagedTouchEnd"
        >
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
            <p
              v-for="(para, i) in displayParagraphs"
              :key="i"
              :ref="(el) => setParagraphRef(i, el)"
              class="reader-paragraph"
              :class="paragraphClasses(i)"
            >{{ para }}</p>
          </article>
        </div>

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
          <div v-if="fallbackBadgeLabel" class="reader-fallback-wrap" @click.stop>
            <button
              type="button"
              class="reader-fallback-badge"
              :title="chapterFallback?.fallbackReason || '点击打开换源，可永久切换至备用书源'"
              @click="switchSourceOpen = true"
            >
              {{ fallbackBadgeLabel }}
            </button>
          </div>
          <p
            v-for="(para, i) in displayParagraphs"
            :key="i"
            :ref="(el) => setParagraphRef(i, el)"
            class="reader-paragraph"
            :class="paragraphClasses(i)"
          >{{ para }}</p>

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

    <!-- Compact TTS Read-Aloud Bar -->
    <Transition name="chrome-bottom">
      <section
        v-if="ttsPanelOpen && !isEpub"
        class="tts-bar"
        :class="{ 'tts-bar-dark': prefs.themeSpec.isDark, 'tts-bar-chrome-hidden': !chromeVisible }"
        role="region"
        aria-label="语音朗读控制栏"
        tabindex="-1"
        @keydown.esc.stop="closeAndStopTts"
      >
        <div class="row" style="justify-content: space-between; gap: 8px">
          <div class="row" style="gap: 6px">
            <strong style="font-size: 0.86rem">语音朗读</strong>
            <span v-if="tts.currentIndex.value !== null" class="muted" style="font-size: 0.76rem">
              第 {{ tts.currentIndex.value + 1 }} / {{ displayParagraphs.length }} 段
            </span>
          </div>
          <button
            type="button"
            class="btn-icon"
            aria-label="停止并关闭朗读"
            @click="closeAndStopTts"
          >
            ×
          </button>
        </div>

        <p v-if="!tts.supported" class="muted" style="margin: 0; font-size: 0.82rem">
          当前浏览器不支持 Web Speech API 语音朗读，请更换支持语音合成的现代浏览器。
        </p>

        <template v-else>
          <div class="tts-bar-row">
            <button
              type="button"
              class="btn-ghost btn-xs"
              :disabled="displayParagraphs.length === 0 || (tts.currentIndex.value ?? 0) <= 0"
              @click="tts.prevParagraph()"
            >
              上一段
            </button>
            <button
              type="button"
              class="btn-xs"
              :disabled="displayParagraphs.length === 0"
              @click="tts.togglePlayPause()"
            >
              {{ tts.isPlaying.value ? '暂停' : tts.isPaused.value ? '继续' : '播放' }}
            </button>
            <button
              type="button"
              class="btn-ghost btn-xs"
              :disabled="!tts.isActive.value"
              @click="tts.stop()"
            >
              停止
            </button>
            <button
              type="button"
              class="btn-ghost btn-xs"
              :disabled="
                displayParagraphs.length === 0 ||
                (tts.currentIndex.value !== null && tts.currentIndex.value >= displayParagraphs.length - 1)
              "
              @click="tts.nextParagraph()"
            >
              下一段
            </button>

            <select
              class="tts-select"
              aria-label="朗读语速"
              :value="tts.rate.value"
              @change="handleTtsRateChange"
            >
              <option v-for="r in TTS_RATES" :key="r" :value="r">
                {{ r.toFixed(r === 1 || r === 2 ? 1 : 2).replace(/\.00$/, '.0').replace(/(\.\d)0$/, '$1') }}x
              </option>
            </select>

            <select
              v-if="tts.voiceOptions.value.length > 0"
              class="tts-select tts-voice-select"
              aria-label="朗读声音"
              :value="tts.selectedVoiceUri.value"
              @change="handleTtsVoiceChange"
            >
              <option
                v-for="v in tts.voiceOptions.value"
                :key="v.voiceURI"
                :value="v.voiceURI"
              >
                {{ v.name }} ({{ v.lang }})
              </option>
            </select>
          </div>
          <div v-if="tts.statusMessage.value" class="tts-status">
            {{ tts.statusMessage.value }}
          </div>
        </template>
      </section>
    </Transition>

    <!-- Auto-hiding bottom bar -->
    <Transition name="chrome-bottom">
      <footer v-show="chromeVisible && ((!isEpub && chapters.length > 0) || isEpub)" class="reader-bottombar" :class="{ 'reader-bottombar-epub-only': isEpub }">
        <div v-if="!isEpub && chapters.length > 0" class="reader-bottombar-progress">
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
            <span class="reader-progress-text">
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
        </div>

        <div class="reader-mobile-dock" role="toolbar" aria-label="快捷阅读工具">
          <button type="button" class="reader-dock-btn" @click="tocOpen = true">
            <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <line x1="8" y1="6" x2="21" y2="6" />
              <line x1="8" y1="12" x2="21" y2="12" />
              <line x1="8" y1="18" x2="21" y2="18" />
              <line x1="3" y1="6" x2="3.01" y2="6" />
              <line x1="3" y1="12" x2="3.01" y2="12" />
              <line x1="3" y1="18" x2="3.01" y2="18" />
            </svg>
            <span>目录</span>
          </button>
          <button type="button" class="reader-dock-btn" @click="openAnnotationsDrawer(drawerTab)">
            <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M12 20h9" />
              <path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z" />
            </svg>
            <span>标注</span>
          </button>
          <button
            v-if="resolvedType === 'ONLINE'"
            type="button"
            class="reader-dock-btn"
            @click="cacheOpen = true"
          >
            <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" />
              <polyline points="7 10 12 15 17 10" />
              <line x1="12" y1="15" x2="12" y2="3" />
            </svg>
            <span>缓存</span>
          </button>
          <button
            v-else-if="!isEpub"
            type="button"
            class="reader-dock-btn"
            :class="{ active: ttsPanelOpen || tts.isActive.value }"
            @click="toggleTtsPanel"
          >
            <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <polygon points="11 5 6 9 2 9 2 15 6 15 11 19 11 5" />
              <path d="M15.54 8.46a5 5 0 0 1 0 7.07" />
            </svg>
            <span>{{ tts.isPlaying.value ? '朗读中' : '朗读' }}</span>
          </button>
          <button type="button" class="reader-dock-btn" @click="settingsOpen = true">
            <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <circle cx="12" cy="12" r="3" />
              <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.85 1 1.51 1H21a2 2 0 0 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
            </svg>
            <span>设置</span>
          </button>
        </div>
      </footer>
    </Transition>

    <!-- Mobile reader overflow actions bottom sheet -->
    <Teleport to="body">
      <Transition name="sheet-fade">
        <div v-if="moreMenuOpen" class="sheet-backdrop" @click.self="moreMenuOpen = false">
          <section
            class="settings-sheet reader-more-sheet"
            :class="{ 'settings-sheet-dark': prefs.themeSpec.isDark }"
            role="dialog"
            aria-modal="true"
            aria-label="更多阅读操作"
          >
            <div class="sheet-header">
              <h3 style="margin: 0; font-size: 1rem">阅读操作</h3>
              <button type="button" class="btn-icon" aria-label="关闭" @click="moreMenuOpen = false">×</button>
            </div>
            <div class="sheet-body reader-more-list">
              <button
                v-if="resolvedType === 'ONLINE'"
                type="button"
                class="reader-more-item"
                @click="runMoreAction('cache')"
              >
                <span class="reader-more-title">离线缓存章节</span>
                <span class="reader-more-hint">固定保留，断网可继续阅读</span>
              </button>
              <button
                v-if="resolvedType === 'ONLINE'"
                type="button"
                class="reader-more-item"
                @click="runMoreAction('archive')"
              >
                <span class="reader-more-title">导出为 EPUB / TXT</span>
                <span class="reader-more-hint">打包为本地副本并可下载保存</span>
              </button>
              <button
                v-if="resolvedType === 'ONLINE'"
                type="button"
                class="reader-more-item"
                @click="runMoreAction('switch')"
              >
                <span class="reader-more-title">一键换源</span>
                <span class="reader-more-hint">切换至更稳定或更新更快的书源</span>
              </button>
              <button
                v-if="!isEpub"
                type="button"
                class="reader-more-item"
                @click="runMoreAction('tts')"
              >
                <span class="reader-more-title">{{ tts.isPlaying.value ? '语音朗读（播放中）' : '语音朗读 (TTS)' }}</span>
                <span class="reader-more-hint">使用浏览器语音引擎朗读本章</span>
              </button>
              <button
                type="button"
                class="reader-more-item"
                @click="runMoreAction('annotations')"
              >
                <span class="reader-more-title">书签与高亮笔记</span>
                <span class="reader-more-hint">查看、编辑或导出阅读标注</span>
              </button>
              <button
                type="button"
                class="reader-more-item"
                @click="runMoreAction('toc')"
              >
                <span class="reader-more-title">目录</span>
                <span class="reader-more-hint">共 {{ tocItems.length }} 章</span>
              </button>
              <button
                type="button"
                class="reader-more-item"
                @click="runMoreAction('settings')"
              >
                <span class="reader-more-title">排版与主题设置</span>
                <span class="reader-more-hint">字体、字号、行高、背景主题</span>
              </button>
            </div>
          </section>
        </div>
      </Transition>
    </Teleport>

    <!-- Virtual-scrolled TOC drawer (smooth for 5,000+ chapters) -->
    <VirtualTocDrawer
      :open="tocOpen"
      :title="bookTitle || '目录'"
      :items="tocItems"
      :active-index="currentChapterIdx"
      :active-href="epubActiveHref"
      :dark="prefs.themeSpec.isDark"
      :show-cache-action="resolvedType === 'ONLINE'"
      @close="tocOpen = false"
      @select="handleTocSelect"
      @open-cache="openCacheFromToc"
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

    <!-- Export Online Book Modal -->
    <ArchiveBookModal
      :open="archiveOpen"
      :book-id="bookId"
      :book-title="bookTitle"
      @close="archiveOpen = false"
      @archived="handleBookArchived"
    />

    <!-- In-Place Offline Cache Modal -->
    <OfflineCacheModal
      :open="cacheOpen"
      :book-id="bookId"
      :book-title="bookTitle"
      :current-chapter-index="currentChapterIdx"
      :total-chapters="chapters.length"
      @close="cacheOpen = false"
    />

    <!-- Bookmarks, Highlights & Notes Drawer -->
    <Teleport to="body">
      <Transition name="drawer-fade">
        <div v-if="bookmarksOpen" class="drawer-backdrop" @click.self="bookmarksOpen = false">
          <aside
            class="toc-drawer"
            :class="{ 'toc-drawer-dark': prefs.themeSpec.isDark }"
            role="dialog"
            aria-modal="true"
            aria-label="书签、高亮与笔记"
          >
            <div class="toc-drawer-header">
              <h3 class="toc-title">书签与笔记</h3>
              <button type="button" class="btn-icon" aria-label="关闭标注抽屉" @click="bookmarksOpen = false">×</button>
            </div>

            <div class="toc-toolbar">
              <div class="segmented" role="tablist" aria-label="标注视图">
                <button
                  type="button"
                  role="tab"
                  :aria-selected="drawerTab === 'bookmarks'"
                  :class="{ active: drawerTab === 'bookmarks' }"
                  @click="drawerTab = 'bookmarks'"
                >
                  书签（{{ bookmarks.length }}）
                </button>
                <button
                  type="button"
                  role="tab"
                  :aria-selected="drawerTab === 'highlights'"
                  :class="{ active: drawerTab === 'highlights' }"
                  @click="drawerTab = 'highlights'"
                >
                  高亮与笔记（{{ highlights.length }}）
                </button>
              </div>
              <div class="export-btn-row">
                <button
                  type="button"
                  class="btn-ghost btn-xs"
                  style="flex: 1"
                  @click="exportBookAnnotations('md')"
                >
                  导出 Markdown
                </button>
                <button
                  type="button"
                  class="btn-ghost btn-xs"
                  style="flex: 1"
                  @click="exportBookAnnotations('txt')"
                >
                  导出 TXT
                </button>
              </div>
              <StatusBanner
                v-if="exportNotice"
                kind="success"
                :message="exportNotice"
                dismissible
                @dismiss="exportNotice = ''"
              />
            </div>

            <!-- Tab: Bookmarks -->
            <div
              v-if="drawerTab === 'bookmarks'"
              class="drawer-scroll-pane"
            >
              <button type="button" :disabled="bookmarkBusy || bookmarksUnsupported" @click="toggleBookmark">
                {{ currentBookmark ? '移除当前位置书签' : '添加当前位置书签' }}
              </button>
              <StatusBanner v-if="bookmarkNotice" kind="warning" :message="bookmarkNotice" />
              <p v-if="bookmarks.length === 0 && !bookmarkNotice" class="muted" style="font-size: 0.9rem; margin: 0">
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

            <!-- Tab: Highlights & Notes -->
            <div
              v-else
              class="drawer-scroll-pane"
            >
              <StatusBanner v-if="highlightNotice" kind="warning" :message="highlightNotice" />

              <div v-if="!highlightsUnsupported" class="highlight-form-box stack">
                <div class="row" style="justify-content: space-between; gap: 6px">
                  <span style="font-size: 0.82rem; font-weight: 600">添加高亮</span>
                  <button type="button" class="btn-ghost btn-xs" @click="captureCurrentSelection">
                    读取选中文字
                  </button>
                </div>

                <label v-if="!isEpub && displayParagraphs.length > 0 && !newHighlightSelection" class="field">
                  <span class="muted" style="font-size: 0.76rem">选择当前章段落</span>
                  <select v-model.number="newHighlightParagraphIdx" class="highlight-para-select">
                    <option v-for="(p, idx) in displayParagraphs" :key="idx" :value="idx">
                      第 {{ idx + 1 }} 段：{{ p.slice(0, 28) }}{{ p.length > 28 ? '…' : '' }}
                    </option>
                  </select>
                </label>

                <div class="highlight-preview">
                  {{ newHighlightPreview.slice(0, 140) }}{{ newHighlightPreview.length > 140 ? '…' : '' }}
                </div>

                <div class="hl-color-pills" role="group" aria-label="选择高亮颜色">
                  <button
                    v-for="color in HIGHLIGHT_COLORS"
                    :key="color"
                    type="button"
                    class="hl-color-pill"
                    :class="[`hl-${color}`, { active: newHighlightColor === color }]"
                    :aria-pressed="newHighlightColor === color"
                    @click="newHighlightColor = color"
                  >
                    <span class="hl-dot" :class="`hl-dot-${color}`" aria-hidden="true" />
                    <span>{{ HIGHLIGHT_COLOR_LABELS[color] }}</span>
                  </button>
                </div>

                <textarea
                  v-model="newHighlightNote"
                  class="highlight-textarea"
                  rows="2"
                  placeholder="可选：写下阅读笔记或想法..."
                />

                <button
                  type="button"
                  class="btn-sm"
                  :disabled="highlightBusy || !newHighlightPreview"
                  @click="createHighlight"
                >
                  {{ highlightBusy ? '保存中...' : '保存高亮' }}
                </button>
              </div>

              <p
                v-if="highlights.length === 0 && !highlightNotice"
                class="muted"
                style="font-size: 0.88rem; margin: 0"
              >
                暂无高亮与笔记。
              </p>

              <div
                v-for="hl in highlights"
                :key="hl.id"
                class="highlight-item"
                :class="`highlight-item-${normalizeHighlightColor(hl.color)}`"
              >
                <button type="button" class="bookmark-jump" @click="jumpToHighlight(hl)">
                  <div class="highlight-excerpt">{{ hl.excerpt }}</div>
                  <div v-if="hl.note && editingHighlightId !== hl.id" class="highlight-note-text">
                    笔记：{{ hl.note }}
                  </div>
                  <div class="muted" style="font-size: 0.74rem">
                    <span class="hl-tag">{{ HIGHLIGHT_COLOR_LABELS[normalizeHighlightColor(hl.color)] }}</span>
                    · 第 {{ hl.chapterIdx + 1 }} 章 · {{ formatDateTime(hl.updatedAt || hl.createdAt) }}
                  </div>
                </button>

                <div v-if="editingHighlightId === hl.id" class="stack" style="gap: 8px; margin-top: 8px">
                  <div class="hl-color-pills" role="group" aria-label="修改高亮颜色">
                    <button
                      v-for="color in HIGHLIGHT_COLORS"
                      :key="color"
                      type="button"
                      class="hl-color-pill"
                      :class="[`hl-${color}`, { active: editingHighlightColor === color }]"
                      :aria-pressed="editingHighlightColor === color"
                      @click="editingHighlightColor = color"
                    >
                      <span class="hl-dot" :class="`hl-dot-${color}`" aria-hidden="true" />
                      <span>{{ HIGHLIGHT_COLOR_LABELS[color] }}</span>
                    </button>
                  </div>
                  <textarea
                    v-model="editingHighlightNote"
                    class="highlight-textarea"
                    rows="2"
                    placeholder="编辑笔记内容..."
                  />
                  <div class="row" style="justify-content: flex-end; gap: 6px">
                    <button type="button" class="btn-ghost btn-xs" @click="cancelEditHighlight">取消</button>
                    <button
                      type="button"
                      class="btn-xs"
                      :disabled="highlightBusy"
                      @click="saveHighlightEdit(hl)"
                    >
                      保存
                    </button>
                  </div>
                </div>

                <div v-else class="row" style="justify-content: flex-end; gap: 6px; margin-top: 6px">
                  <button
                    type="button"
                    class="btn-ghost btn-xs"
                    :disabled="highlightsUnsupported"
                    @click="startEditHighlight(hl)"
                  >
                    编辑
                  </button>
                  <button
                    type="button"
                    class="btn-ghost btn-xs"
                    style="color: var(--danger)"
                    :disabled="highlightsUnsupported"
                    @click="removeHighlight(hl)"
                  >
                    删除
                  </button>
                </div>
              </div>
            </div>
          </aside>
        </div>
      </Transition>
    </Teleport>
  </div>
</template>
