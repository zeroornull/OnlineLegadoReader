<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  api,
  type BookSourceDto,
  type SearchDoneEvent,
  type SearchResultItem,
  type SearchStatusEvent,
  type SourceProbeResponse,
  type SourceScope,
} from '../api/client'
import BookCoverCard from '../components/BookCoverCard.vue'
import SourceDebugModal from '../components/SourceDebugModal.vue'
import SourceStateModal from '../components/SourceStateModal.vue'
import SourcesExploreTab from '../components/SourcesExploreTab.vue'
import SourcesSubscriptionsTab from '../components/SourcesSubscriptionsTab.vue'
import StatusBanner from '../components/StatusBanner.vue'
import { useScrollLock } from '../composables/useScrollLock'
import { useAuthStore } from '../stores/auth'
import { useBookshelfStore } from '../stores/bookshelf'
import { useSourcesStore } from '../stores/sources'
import {
  aggregateSearchResults,
  buildRecoveryProbeRequest,
  cleanAuthorDisplay,
  countExactTitleMatches,
  formatProbeJobProgress,
  formatRelativeTime,
  formatSourceScopeLabel,
  getProbeStatusMeta,
  isExactTitleMatch,
  matchesProbeFilter,
  normalizeRouteSearchQuery,
  parseSourceImportJson,
  SEARCH_AUTO_TIME_BUDGET_MS,
  SEARCH_MAX_AUTO_BATCHES,
  shouldAutoContinueSearch,
  sortSearchResults,
  type ProbeFilterValue,
} from '../utils/format'

const auth = useAuthStore()
const sourcesStore = useSourcesStore()
const bookshelf = useBookshelfStore()
const route = useRoute()
const router = useRouter()

type SourcesTab = 'search' | 'explore' | 'manage' | 'subscriptions'

function resolveTab(raw: unknown): SourcesTab {
  if (raw === 'manage' || raw === 'explore' || raw === 'subscriptions') return raw
  return 'search'
}

const initialRouteQuery = normalizeRouteSearchQuery(route.query.q)
const activeTab = ref<SourcesTab>(initialRouteQuery ? 'search' : resolveTab(route.query.tab))
const manageScope = ref<SourceScope>(
  route.query.scope === 'PUBLIC' ? 'PUBLIC' : 'PRIVATE',
)

// ---------- SSE Streaming Search ----------
const SEARCH_BATCH_SIZE = 30
const SEARCH_BUDGET_MS = 8000

type AutoScanStopReason =
  | 'exact_hit'
  | 'exhausted'
  | 'max_batches'
  | 'time_budget'
  | 'cancelled'
  | 'error'

const query = ref('')
const searchInputRef = ref<HTMLInputElement | null>(null)
const activeSearchQuery = ref('')
const searching = ref(false)
const searchError = ref('')
const searchStatus = ref<SearchStatusEvent | null>(null)
const searchDone = ref<SearchDoneEvent | null>(null)
const searchResults = ref<SearchResultItem[]>([])
const searchLogs = ref<string[]>([])
const failedSourceDetails = ref<string[]>([])
const showRawLogs = ref(false)
const aggregateByTitleAuthor = ref(true)
const expandedGroupKeys = ref<Set<string>>(new Set())
const addingKey = ref<string | null>(null)
const addedKeys = ref<Set<string>>(new Set())
const searchFeedback = ref('')
const autoScanActive = ref(false)
const autoScanBatch = ref(0)
const autoScanBatchesCompleted = ref(0)
const autoScanScannedSources = ref(0)
const autoScanPoolTotal = ref<number | null>(null)
const autoScanElapsedMs = ref(0)
const autoScanStopReason = ref<AutoScanStopReason | null>(null)
let searchAbort: AbortController | null = null
let searchGeneration = 0
let lastAutoSearchQuery = ''
let seenSearchKeys = new Set<string>()
let seenSearchFailures = new Set<string>()

const sortedSearchResults = computed(() =>
  sortSearchResults(searchResults.value, activeSearchQuery.value),
)
const aggregatedResults = computed(() =>
  aggregateSearchResults(searchResults.value, activeSearchQuery.value),
)
const exactMatchCount = computed(() =>
  countExactTitleMatches(searchResults.value, activeSearchQuery.value),
)
const exactGroupCount = computed(() =>
  countExactTitleMatches(aggregatedResults.value, activeSearchQuery.value),
)

const autoScanScannedLabel = computed(() =>
  autoScanPoolTotal.value !== null
    ? `${autoScanScannedSources.value}/${autoScanPoolTotal.value}`
    : `${autoScanScannedSources.value}`,
)

function resolveNextSearchOffset(done: SearchDoneEvent | null): number | null {
  if (!done) return null
  if (typeof done.nextOffset === 'number' && Number.isFinite(done.nextOffset) && done.nextOffset >= 0) {
    return Math.trunc(done.nextOffset)
  }
  if (
    done.hasMore === true &&
    typeof done.offset === 'number' &&
    typeof done.totalSources === 'number' &&
    Number.isFinite(done.offset) &&
    Number.isFinite(done.totalSources)
  ) {
    return Math.max(0, Math.trunc(done.offset + done.totalSources))
  }
  return null
}

const remainingSourcesCount = computed<number | null>(() => {
  const done = searchDone.value
  if (!done) return null
  if (typeof done.remainingSources === 'number' && Number.isFinite(done.remainingSources)) {
    return Math.max(0, Math.trunc(done.remainingSources))
  }
  if (
    typeof done.poolTotal === 'number' &&
    typeof done.nextOffset === 'number' &&
    Number.isFinite(done.poolTotal) &&
    Number.isFinite(done.nextOffset)
  ) {
    return Math.max(0, Math.trunc(done.poolTotal - done.nextOffset))
  }
  return null
})

const nextSearchOffset = computed<number | null>(() => resolveNextSearchOffset(searchDone.value))

const canContinueSearch = computed(() => {
  const done = searchDone.value
  if (searching.value || !done || !activeSearchQuery.value) return false
  if (done.hasMore === false) return false
  if (nextSearchOffset.value === null) return false
  return Boolean(
    done.hasMore === true ||
      (remainingSourcesCount.value !== null && remainingSourcesCount.value > 0) ||
      done.nextOffset != null,
  )
})

const continueSearchLabel = computed(() => {
  if (remainingSourcesCount.value !== null) {
    return `继续搜下一批（+${SEARCH_BATCH_SIZE} 条，剩余 ${remainingSourcesCount.value} 条）`
  }
  return `继续搜下一批（+${SEARCH_BATCH_SIZE} 条）`
})

const searchSummaryText = computed(() => {
  const done = searchDone.value
  if (!done) return ''
  const parts: string[] = []
  if (autoScanBatchesCompleted.value > 1) {
    parts.push(`用时 ${(Math.max(0, autoScanElapsedMs.value) / 1000).toFixed(1)}s`)
    parts.push(
      `已自动续扫至 ${autoScanScannedLabel.value} 个源（${autoScanBatchesCompleted.value} 批）`,
    )
  } else {
    if (typeof done.elapsedMs === 'number' && Number.isFinite(done.elapsedMs)) {
      parts.push(`用时 ${(Math.max(0, done.elapsedMs) / 1000).toFixed(1)}s`)
    }
    if (typeof done.totalSources === 'number' && Number.isFinite(done.totalSources)) {
      const poolPart =
        typeof done.poolTotal === 'number' && Number.isFinite(done.poolTotal)
          ? `（源池共 ${done.poolTotal}）`
          : ''
      parts.push(`本轮 ${done.totalSources} 源${poolPart}`)
    } else if (typeof done.poolTotal === 'number' && Number.isFinite(done.poolTotal)) {
      parts.push(`源池共 ${done.poolTotal} 源`)
    }
  }
  parts.push(`命中 ${searchResults.value.length} 条`)
  return parts.join(' · ')
})

function toggleGroupExpanded(groupKey: string) {
  const next = new Set(expandedGroupKeys.value)
  if (next.has(groupKey)) {
    next.delete(groupKey)
  } else {
    next.add(groupKey)
  }
  expandedGroupKeys.value = next
}

const failedSourcesCount = computed(() => {
  if (searchDone.value && typeof searchDone.value.failedSources === 'number') {
    return searchDone.value.failedSources
  }
  return failedSourceDetails.value.length
})

const failedSummaryMessage = computed(() => {
  const count = failedSourcesCount.value
  if (count <= 0) return ''
  const done = searchDone.value
  const counts: string[] = [`${count} 个书源搜索失败`]
  if (done?.succeededSources !== undefined) {
    counts.push(`成功 ${done.succeededSources}`)
  }
  if (done?.totalSources !== undefined) {
    counts.push(`总计 ${done.totalSources}`)
  }
  if (done?.skippedSources) {
    counts.push(`跳过 ${done.skippedSources}`)
  }
  const preview = failedSourceDetails.value.slice(0, 2).join('；')
  return preview
    ? `${counts.join(' · ')}。摘要：${preview}（点击下方「搜索详情」查看完整明细）`
    : `${counts.join(' · ')}。请点击「搜索详情」查看失败原因（如超时、网络受限或规则异常）。`
})

interface SearchBatchOutcome {
  done: SearchDoneEvent | null
  fatalError: boolean
  aborted: boolean
}

function resetAutoScanState() {
  autoScanActive.value = false
  autoScanBatch.value = 0
  autoScanBatchesCompleted.value = 0
  autoScanScannedSources.value = 0
  autoScanPoolTotal.value = null
  autoScanElapsedMs.value = 0
  autoScanStopReason.value = null
}

async function runSearchBatch(
  q: string,
  offset: number,
  controller: AbortController,
  gen: number,
): Promise<SearchBatchOutcome> {
  let doneEvent: SearchDoneEvent | null = null
  let fatalError = false
  let aborted = false
  const isStale = () => gen !== searchGeneration || controller.signal.aborted

  try {
    await api.streamSearch(
      q,
      {
        onRawEvent: (evName, data) => {
          if (isStale()) return
          searchLogs.value.push(`[${evName}] ${data}`)
        },
        onStatus: (status) => {
          if (isStale()) return
          searchStatus.value = status
          if (status.error) {
            const label = status.sourceName ? `${status.sourceName}: ${status.error}` : status.error
            if (!seenSearchFailures.has(label)) {
              seenSearchFailures.add(label)
              failedSourceDetails.value.push(label)
            }
          }
        },
        onResult: (item) => {
          if (isStale() || seenSearchKeys.has(item.key)) return
          seenSearchKeys.add(item.key)
          searchResults.value.push(item)
        },
        onDone: (summary) => {
          if (isStale()) return
          doneEvent = summary
          searchDone.value = summary
        },
        onError: (msg) => {
          if (isStale()) return
          searchError.value = msg
        },
      },
      {
        offset,
        limit: SEARCH_BATCH_SIZE,
        budgetMs: SEARCH_BUDGET_MS,
        signal: controller.signal,
      },
    )
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') {
      aborted = true
    } else if (!isStale()) {
      fatalError = true
      searchError.value = e instanceof Error ? e.message : '搜索流连接失败'
    }
  }

  return {
    done: doneEvent,
    fatalError,
    aborted: aborted || controller.signal.aborted,
  }
}

async function executeSearch(q: string, offset: number, append: boolean) {
  stopSearch(false)
  const gen = ++searchGeneration
  if (!append) {
    activeSearchQuery.value = q
    searchResults.value = []
    searchLogs.value = []
    failedSourceDetails.value = []
    searchDone.value = null
    expandedGroupKeys.value = new Set()
    seenSearchKeys = new Set()
    seenSearchFailures = new Set()
  }
  resetAutoScanState()
  searchStatus.value = null
  searchError.value = ''
  searchFeedback.value = ''
  searching.value = true

  const controller = new AbortController()
  searchAbort = controller
  const allowAutoScan = !append && offset === 0
  const startedAt = Date.now()
  let currentOffset = offset
  let batchesCompleted = 0
  let scannedSources = 0

  try {
    while (gen === searchGeneration && !controller.signal.aborted) {
      if (batchesCompleted > 0) {
        autoScanActive.value = true
        autoScanBatch.value = batchesCompleted + 1
      }

      const batch = await runSearchBatch(q, currentOffset, controller, gen)
      if (gen !== searchGeneration || controller.signal.aborted || batch.aborted) {
        break
      }

      batchesCompleted += 1
      const elapsedMs = Math.max(0, Date.now() - startedAt)
      if (allowAutoScan && batch.done) {
        const nextOff = resolveNextSearchOffset(batch.done)
        if (nextOff !== null) {
          scannedSources = Math.max(scannedSources, nextOff)
        } else if (
          typeof batch.done.totalSources === 'number' &&
          Number.isFinite(batch.done.totalSources)
        ) {
          scannedSources += Math.max(0, Math.trunc(batch.done.totalSources))
        }
        if (typeof batch.done.poolTotal === 'number' && Number.isFinite(batch.done.poolTotal)) {
          const poolTotal = Math.max(0, Math.trunc(batch.done.poolTotal))
          autoScanPoolTotal.value = poolTotal
          scannedSources = Math.min(scannedSources, poolTotal)
        }
        autoScanBatchesCompleted.value = batchesCompleted
        autoScanScannedSources.value = scannedSources
        autoScanElapsedMs.value = elapsedMs
      }

      if (!allowAutoScan) break

      const nextOffset = resolveNextSearchOffset(batch.done)
      const exactHits = countExactTitleMatches(searchResults.value, q)
      const hasMore = batch.done?.hasMore === true
      const shouldContinue = shouldAutoContinueSearch({
        query: q,
        exactMatchCount: exactHits,
        hasMore,
        nextOffset,
        batchesCompleted,
        maxAutoBatches: SEARCH_MAX_AUTO_BATCHES,
        elapsedMs,
        softTimeBudgetMs: SEARCH_AUTO_TIME_BUDGET_MS,
        cancelled: gen !== searchGeneration || controller.signal.aborted,
        hadError: batch.fatalError,
        previousOffset: currentOffset,
      })

      if (!shouldContinue || nextOffset === null) {
        if (batch.fatalError) {
          autoScanStopReason.value = 'error'
        } else if (exactHits > 0) {
          autoScanStopReason.value = 'exact_hit'
        } else if (!hasMore || nextOffset === null) {
          autoScanStopReason.value = 'exhausted'
        } else if (batchesCompleted >= SEARCH_MAX_AUTO_BATCHES) {
          autoScanStopReason.value = 'max_batches'
        } else if (elapsedMs >= SEARCH_AUTO_TIME_BUDGET_MS) {
          autoScanStopReason.value = 'time_budget'
        }
        break
      }

      currentOffset = nextOffset
      searchStatus.value = null
    }
  } finally {
    if (gen === searchGeneration) {
      if (searchAbort === controller) {
        searchAbort = null
      }
      searching.value = false
      autoScanActive.value = false
    }
  }
}

function shouldAutoFocusSearchInput(): boolean {
  if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
    return false
  }
  return window.matchMedia('(hover: hover) and (pointer: fine)').matches
}

function syncSearchQueryFromRoute(rawQuery: unknown) {
  const q = normalizeRouteSearchQuery(rawQuery)
  if (!q || q === lastAutoSearchQuery) return
  lastAutoSearchQuery = q
  if (activeTab.value !== 'search') {
    activeTab.value = 'search'
  }
  query.value = q
  void executeSearch(q, 0, false)
}

async function startSearch() {
  const q = query.value.trim()
  if (!q) return
  lastAutoSearchQuery = q
  if (normalizeRouteSearchQuery(route.query.q) !== q || route.query.tab !== 'search') {
    void router.replace({ query: { ...route.query, tab: 'search', q } })
  }
  await executeSearch(q, 0, false)
}

async function continueSearch() {
  if (!canContinueSearch.value || nextSearchOffset.value === null) return
  await executeSearch(activeSearchQuery.value, nextSearchOffset.value, true)
}

function stopSearch(userCancelled = false) {
  searchGeneration += 1
  const wasSearching = searching.value
  searchAbort?.abort()
  searchAbort = null
  searching.value = false
  autoScanActive.value = false
  if (userCancelled && wasSearching) {
    autoScanStopReason.value = 'cancelled'
  }
}

async function addResultToBookshelf(item: SearchResultItem) {
  addingKey.value = item.key
  searchFeedback.value = ''
  try {
    const added = await bookshelf.addBook({
      bookId: item.bookId,
      sourceId: item.sourceId,
      bookUrl: item.bookUrl,
      name: item.name,
      author: item.author,
      coverUrl: item.coverUrl,
      intro: item.intro,
      latestChapter: item.latestChapter,
    })
    if (added) {
      addedKeys.value.add(item.key)
      searchFeedback.value = `已将《${item.name}》加入书架`
    } else if (bookshelf.notice) {
      searchFeedback.value = bookshelf.notice
    }
  } catch (e) {
    searchError.value = e instanceof Error ? e.message : '加入书架失败'
  } finally {
    addingKey.value = null
  }
}

// ---------- Source Management ----------
const canEditCurrentScope = computed(
  () => manageScope.value === 'PRIVATE' || auth.isAdmin,
)

const displayedSources = computed(() =>
  manageScope.value === 'PUBLIC' ? sourcesStore.publicSources : sourcesStore.privateSources,
)

const sourceFilter = ref('')
const probeStatusFilter = ref<ProbeFilterValue>('ALL')
const probeKeyword = ref('星')
const probeAutoDisable = ref(true)
const probeThreshold = ref(3)

const PROBE_FILTER_OPTIONS: ReadonlyArray<{ value: ProbeFilterValue; label: string }> = [
  { value: 'ALL', label: '全部' },
  { value: 'OK', label: '正常' },
  { value: 'FAILING', label: '异常' },
  { value: 'AUTO_DISABLED', label: '自动停用' },
  { value: 'NEVER', label: '未测' },
]

const probeFilterCounts = computed<Record<ProbeFilterValue, number>>(() => {
  const counts: Record<ProbeFilterValue, number> = {
    ALL: displayedSources.value.length,
    OK: 0,
    FAILING: 0,
    AUTO_DISABLED: 0,
    NEVER: 0,
  }
  for (const s of displayedSources.value) {
    if (matchesProbeFilter(s, 'OK')) counts.OK += 1
    else if (matchesProbeFilter(s, 'FAILING')) counts.FAILING += 1
    else if (matchesProbeFilter(s, 'AUTO_DISABLED')) counts.AUTO_DISABLED += 1
    else if (matchesProbeFilter(s, 'NEVER')) counts.NEVER += 1
  }
  return counts
})

const currentProbeSummary = computed(
  () => sourcesStore.probeSummaryByScope[manageScope.value] ?? null,
)

const currentProbeResult = computed(
  () => sourcesStore.lastProbeResultByScope[manageScope.value] ?? null,
)

const currentFullProbeStatus = computed(
  () => sourcesStore.fullProbeStatusByScope[manageScope.value] ?? null,
)

const currentFullProbeRunning = computed(
  () => Boolean(currentFullProbeStatus.value?.running),
)

const currentFullProbeIsRecovery = computed(() =>
  sourcesStore.isScopeRecoveryProbe(manageScope.value),
)

const currentRecoveryProbeRunning = computed(
  () => currentFullProbeRunning.value && currentFullProbeIsRecovery.value,
)

const autoDisabledCount = computed<number>(
  () => currentProbeSummary.value?.autoDisabled ?? probeFilterCounts.value.AUTO_DISABLED,
)

const currentRecoveryUnrecoveredCount = computed<number>(() => {
  const st = currentFullProbeStatus.value
  if (!st) return 0
  return st.empty + st.timeout + st.ssrfBlocked + st.error
})

const currentFullProbeProgress = computed(() =>
  formatProbeJobProgress(currentFullProbeStatus.value, {
    recoveryOnly: currentFullProbeIsRecovery.value,
  }),
)

const isAnyProbeBusy = computed(
  () =>
    sourcesStore.probing ||
    sourcesStore.probingSourceId !== null ||
    sourcesStore.startingFullProbe ||
    currentFullProbeRunning.value,
)

const filteredSources = computed(() => {
  const q = sourceFilter.value.trim().toLowerCase()
  return displayedSources.value.filter((s) => {
    if (!matchesProbeFilter(s, probeStatusFilter.value)) return false
    if (!q) return true
    return (
      s.name.toLowerCase().includes(q) ||
      s.sourceUrl.toLowerCase().includes(q) ||
      (s.groupName ?? '').toLowerCase().includes(q)
    )
  })
})

function probeMeta(source: BookSourceDto) {
  return getProbeStatusMeta(source.lastCheckStatus, source.autoDisabledAt, source.enabled)
}

function probeBadgeLabel(source: BookSourceDto): string {
  const meta = probeMeta(source)
  if (meta.key === 'OK' && source.lastCheckLatencyMs != null) {
    return `正常 ${source.lastCheckLatencyMs}ms`
  }
  return meta.label
}

function normalizeProbeKeyword(): string {
  const trimmed = probeKeyword.value.trim().slice(0, 32)
  probeKeyword.value = trimmed || '星'
  return probeKeyword.value
}

function normalizeProbeThreshold(): number {
  const num = Number(probeThreshold.value)
  const clamped = Number.isFinite(num) ? Math.min(10, Math.max(1, Math.trunc(num))) : 3
  probeThreshold.value = clamped
  return clamped
}

function formatProbeResultBanner(res: SourceProbeResponse): string {
  return `正常 ${res.ok} · 空结果 ${res.empty} · 超时 ${res.timeout} · SSRF拦截 ${res.ssrfBlocked} · 失败 ${res.error} · 自动停用 ${res.autoDisabledCount}`
}

async function runBatchProbe() {
  if (!canEditCurrentScope.value) return
  actionNotice.value = ''
  await sourcesStore.probeBatch({
    scope: manageScope.value,
    keyword: normalizeProbeKeyword(),
    autoDisable: probeAutoDisable.value,
    failureThreshold: normalizeProbeThreshold(),
  })
}

async function runFullPoolProbe() {
  if (!canEditCurrentScope.value) return
  actionNotice.value = ''
  await sourcesStore.startFullProbe({
    scope: manageScope.value,
    keyword: normalizeProbeKeyword(),
    autoDisable: probeAutoDisable.value,
    failureThreshold: normalizeProbeThreshold(),
  })
}

async function runRecoveryProbe() {
  if (!canEditCurrentScope.value || autoDisabledCount.value === 0) return
  actionNotice.value = ''
  await sourcesStore.startFullProbe(buildRecoveryProbeRequest(manageScope.value))
}

async function stopFullPoolProbe() {
  if (!canEditCurrentScope.value) return
  actionNotice.value = ''
  await sourcesStore.cancelFullProbe(manageScope.value)
}

async function runSingleProbe(source: BookSourceDto) {
  if (!canEditCurrentScope.value) return
  actionNotice.value = ''
  await sourcesStore.probeOne(source, {
    keyword: normalizeProbeKeyword(),
    autoDisable: probeAutoDisable.value,
    failureThreshold: normalizeProbeThreshold(),
  })
}

async function reEnableSource(source: BookSourceDto) {
  if (!canEditCurrentScope.value) return
  actionNotice.value = ''
  const ok = await sourcesStore.updateSource(source.id, { enabled: true })
  if (ok) {
    actionNotice.value = `已重新启用书源「${source.name}」`
  }
}

// Import modal state
const importModalOpen = ref(false)
const importScope = ref<SourceScope>('PRIVATE')
const importJson = ref('')
const importError = ref('')
const importing = ref(false)

// Single-edit modal state
const editingSource = ref<BookSourceDto | null>(null)
const editName = ref('')
const editUrl = ref('')
const editGroup = ref('')
const editRawJson = ref('')
const editError = ref('')
const savingEdit = ref(false)

// Export feedback & modals
const actionNotice = ref('')
const confirmDeleteSource = ref<BookSourceDto | null>(null)
const debugSource = ref<BookSourceDto | null>(null)
const stateSource = ref<BookSourceDto | null>(null)
useScrollLock(
  computed(() => Boolean(importModalOpen.value || editingSource.value || confirmDeleteSource.value)),
)

function handleEscape(ev: KeyboardEvent) {
  if (ev.key !== 'Escape') return
  if (confirmDeleteSource.value) {
    confirmDeleteSource.value = null
  } else if (editingSource.value) {
    editingSource.value = null
  } else if (importModalOpen.value) {
    importModalOpen.value = false
  }
}

function openImportModal(scope: SourceScope) {
  importScope.value = scope === 'PUBLIC' && !auth.isAdmin ? 'PRIVATE' : scope
  importJson.value = ''
  importError.value = ''
  importModalOpen.value = true
}

function handleImportFile(ev: Event) {
  const input = ev.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  void file.text().then((txt) => {
    importJson.value = txt
  })
  input.value = ''
}

async function submitImport() {
  importError.value = ''
  try {
    parseSourceImportJson(importJson.value)
  } catch (e) {
    importError.value = e instanceof Error ? e.message : 'JSON 校验失败'
    return
  }

  importing.value = true
  try {
    await sourcesStore.importBatch(importScope.value, importJson.value)
    importModalOpen.value = false
    manageScope.value = importScope.value
  } catch (e) {
    importError.value = e instanceof Error ? e.message : '导入书源失败'
  } finally {
    importing.value = false
  }
}

async function openEditModal(source: BookSourceDto) {
  editingSource.value = source
  editName.value = source.name
  editUrl.value = source.sourceUrl
  editGroup.value = source.groupName ?? ''
  editError.value = ''
  editRawJson.value = ''
  try {
    editRawJson.value = await sourcesStore.exportSourceJson(source)
  } catch (e) {
    editError.value = e instanceof Error ? e.message : '加载书源定义失败'
  }
}

async function saveEdit() {
  if (!editingSource.value) return
  editError.value = ''
  savingEdit.value = true
  try {
    const ok = await sourcesStore.updateSource(editingSource.value.id, {
      name: editName.value.trim(),
      sourceUrl: editUrl.value.trim(),
      groupName: editGroup.value.trim() || null,
      rawJson: editRawJson.value,
    })
    if (ok) {
      editingSource.value = null
    } else {
      editError.value = sourcesStore.error || sourcesStore.notice || '保存失败'
      sourcesStore.error = ''
      sourcesStore.notice = ''
    }
  } catch (e) {
    editError.value = e instanceof Error ? e.message : '保存失败'
  } finally {
    savingEdit.value = false
  }
}

async function exportSingle(source: BookSourceDto) {
  if (source.scope === 'PUBLIC' && !auth.isAdmin) return
  try {
    const json = await sourcesStore.exportSourceJson(source)
    downloadJsonFile(`${source.name.replace(/[^\w\u4e00-\u9fa5-]+/g, '_')}.json`, json)
    actionNotice.value = `已导出书源「${source.name}」`
  } catch (e) {
    sourcesStore.error = e instanceof Error ? e.message : '导出失败'
  }
}

async function exportScopeBatch() {
  if (!canEditCurrentScope.value) return
  const list = displayedSources.value
  if (list.length === 0) return
  sourcesStore.error = ''
  try {
    const settled = await Promise.allSettled(
      list.map(async (src) => {
        const raw = await sourcesStore.exportSourceJson(src)
        try {
          return JSON.parse(raw) as unknown
        } catch {
          return {
            bookSourceName: src.name,
            bookSourceUrl: src.sourceUrl,
            bookSourceGroup: src.groupName ?? '',
            enabled: src.enabled,
          }
        }
      }),
    )
    const payload: unknown[] = []
    let failedCount = 0
    let firstError = ''
    for (const res of settled) {
      if (res.status === 'fulfilled') {
        payload.push(res.value)
      } else {
        failedCount += 1
        if (!firstError) {
          firstError = res.reason instanceof Error ? res.reason.message : '导出失败'
        }
      }
    }
    if (payload.length === 0) {
      sourcesStore.error = firstError || '导出书源失败'
      return
    }
    downloadJsonFile(
      `online-reader-${manageScope.value.toLowerCase()}-sources.json`,
      JSON.stringify(payload, null, 2),
    )
    if (failedCount > 0) {
      sourcesStore.error = `部分书源导出失败（${failedCount} 条）：${firstError}`
    }
    actionNotice.value = `已导出 ${payload.length} 条 ${manageScope.value} 书源`
  } catch (e) {
    sourcesStore.error = e instanceof Error ? e.message : '导出书源失败'
  }
}

function downloadJsonFile(filename: string, content: string) {
  const blob = new Blob([content], { type: 'application/json;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  a.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

async function confirmRemoveSource() {
  if (!confirmDeleteSource.value) return
  await sourcesStore.removeSource(confirmDeleteSource.value.id)
  confirmDeleteSource.value = null
}

function healthColor(score: number): string {
  if (score >= 80) return '#16a34a'
  if (score >= 50) return '#d97706'
  return '#dc2626'
}

watch(
  () => route.query.q,
  (nextQ) => {
    syncSearchQueryFromRoute(nextQ)
  },
)

watch(
  () => [activeTab.value, manageScope.value] as const,
  ([tab, scope], prev) => {
    void router.replace({ query: { ...route.query, tab, scope } })
    const prevTab = prev?.[0]
    const prevScope = prev?.[1]
    if (tab === 'manage') {
      if (prevTab !== 'manage') {
        void sourcesStore.loadAutomationStatus()
        void sourcesStore.loadProbeSummary(scope)
        if (scope === 'PRIVATE' || auth.isAdmin) {
          void sourcesStore.loadFullProbeStatus(scope)
        }
      } else if (prevScope !== scope) {
        if (prevScope) {
          sourcesStore.stopFullProbePolling(prevScope)
        }
        void sourcesStore.loadProbeSummary(scope)
        if (scope === 'PRIVATE' || auth.isAdmin) {
          void sourcesStore.loadFullProbeStatus(scope)
        }
      }
    } else if (prevTab === 'manage') {
      sourcesStore.stopFullProbePolling()
    }
  },
)

onMounted(() => {
  window.addEventListener('keydown', handleEscape)
  void sourcesStore.load(true)
  const routeSearchQ = normalizeRouteSearchQuery(route.query.q)
  if (routeSearchQ) {
    syncSearchQueryFromRoute(routeSearchQ)
  } else if (activeTab.value === 'search' && shouldAutoFocusSearchInput()) {
    void nextTick(() => {
      searchInputRef.value?.focus()
    })
  }
  if (activeTab.value === 'manage') {
    const tasks: Promise<unknown>[] = [
      sourcesStore.loadProbeSummary(manageScope.value),
      sourcesStore.loadAutomationStatus(),
    ]
    if (canEditCurrentScope.value) {
      tasks.push(sourcesStore.loadFullProbeStatus(manageScope.value))
    }
    void Promise.all(tasks)
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleEscape)
  stopSearch()
  sourcesStore.stopFullProbePolling()
})
</script>

<template>
  <section class="stack">
    <div class="page-header">
      <div>
        <h1 class="page-title">找书与书源</h1>
        <p class="muted" style="margin: 2px 0 0; font-size: 0.88rem">
          已启用 {{ sourcesStore.enabledCount }} / {{ sourcesStore.items.length }} 条书源（公共源池 {{ sourcesStore.publicSources.length }} · 我的私有源 {{ sourcesStore.privateSources.length }}）
        </p>
      </div>
      <div class="segmented sources-tabs" role="tablist" aria-label="找书与书源标签页">
        <button
          type="button"
          :class="{ active: activeTab === 'search' }"
          @click="activeTab = 'search'"
        >
          搜书
        </button>
        <button
          type="button"
          :class="{ active: activeTab === 'explore' }"
          @click="activeTab = 'explore'"
        >
          发现
        </button>
        <button
          type="button"
          :class="{ active: activeTab === 'manage' }"
          @click="activeTab = 'manage'"
        >
          书源
        </button>
        <button
          type="button"
          :class="{ active: activeTab === 'subscriptions' }"
          @click="activeTab = 'subscriptions'"
        >
          订阅
        </button>
      </div>
    </div>

    <!-- Search Tab -->
    <template v-if="activeTab === 'search'">
      <div class="card stack">
        <form class="row sources-search-form" @submit.prevent="startSearch">
          <input
            ref="searchInputRef"
            v-model="query"
            type="search"
            enterkeyhint="search"
            autocapitalize="off"
            autocorrect="off"
            autocomplete="off"
            placeholder="输入书名或作者，边搜边出结果…"
            aria-label="搜书关键词"
            class="sources-search-input"
          />
          <button v-if="!searching" type="submit" :disabled="!query.trim()">搜书</button>
          <button v-else type="button" class="btn-danger" @click="stopSearch(true)">停止</button>
        </form>

        <div class="row" style="justify-content: space-between; font-size: 0.84rem">
          <div class="row" style="gap: 8px">
            <span class="muted">
              <template v-if="searching && autoScanActive">
                <span class="pulse-dot" /> 暂未找到同名书，正在自动多找第 {{ autoScanBatch }}/{{ SEARCH_MAX_AUTO_BATCHES }} 批…（已查 {{ autoScanScannedLabel }} 个书源）
                <template v-if="searchStatus?.activeSources !== undefined">
                  （本批可用源 {{ searchStatus.activeSources }}）
                </template>
              </template>
              <template v-else-if="searching">
                <span class="pulse-dot" /> 正在为你搜书（本批 {{ SEARCH_BATCH_SIZE }} 个书源）…
                <template v-if="searchStatus?.activeSources !== undefined">
                  （本批可用源 {{ searchStatus.activeSources }}）
                </template>
              </template>
              <template v-else-if="searchDone">
                {{ searchSummaryText }}
                <template v-if="aggregateByTitleAuthor && aggregatedResults.length > 0 && aggregatedResults.length !== searchResults.length">
                  （聚合为 {{ aggregatedResults.length }} 本）
                </template>
              </template>
              <template v-else-if="autoScanStopReason === 'cancelled'">
                已取消搜索。
              </template>
              <template v-else-if="searchStatus?.message">
                {{ searchStatus.message }}
              </template>
              <template v-else>
                优先搜索响应最快的书源，找不到同名书时会自动多找几批。
              </template>
            </span>
            <span v-if="!searching && searchDone && exactMatchCount > 0" class="badge badge-ok">
              <template v-if="aggregateByTitleAuthor && exactGroupCount !== exactMatchCount">
                精确匹配 {{ exactGroupCount }} 本（{{ exactMatchCount }} 条）
              </template>
              <template v-else>
                精确匹配 {{ exactMatchCount }} 条
              </template>
            </span>
            <span
              v-if="!searching && searchDone?.cached === true && autoScanBatchesCompleted <= 1"
              class="badge badge-ok"
            >
              缓存秒回
            </span>
            <span v-if="!searching && searchDone?.timedOutBudget" class="badge badge-warn">
              已达本轮时间预算，可继续搜下一批
            </span>
            <span
              v-if="!searching && searchDone && autoScanStopReason === 'max_batches'"
              class="badge badge-muted"
            >
              已达自动续扫上限，可继续搜下一批
            </span>
            <span
              v-if="!searching && searchDone && autoScanStopReason === 'time_budget'"
              class="badge badge-warn"
            >
              已达续扫时间预算，可继续搜下一批
            </span>
            <span
              v-if="!searching && searchDone && autoScanStopReason === 'cancelled' && autoScanScannedSources > 0"
              class="badge badge-muted"
            >
              已取消续扫（已扫 {{ autoScanScannedLabel }}）
            </span>
          </div>
          <div class="row" style="gap: 10px">
            <label class="check-label search-agg-toggle">
              <input v-model="aggregateByTitleAuthor" type="checkbox" />
              <span>按书名+作者聚合</span>
            </label>
            <button
              v-if="searchLogs.length > 0"
              type="button"
              class="btn-ghost btn-xs"
              @click="showRawLogs = !showRawLogs"
            >
              {{ showRawLogs ? '隐藏搜索详情' : `搜索详情 (${searchLogs.length})` }}
            </button>
          </div>
        </div>

        <StatusBanner v-if="searchError" kind="error" :message="searchError" dismissible @dismiss="searchError = ''" />
        <StatusBanner
          v-if="!searching && failedSourcesCount > 0"
          kind="warning"
          title="部分书源失败"
          :message="failedSummaryMessage"
        />
        <StatusBanner v-if="searchFeedback" kind="info" :message="searchFeedback" dismissible @dismiss="searchFeedback = ''" />

        <div v-if="showRawLogs && searchLogs.length > 0" class="log-box">
          <code v-for="(line, idx) in searchLogs" :key="idx">{{ line }}</code>
        </div>
      </div>

      <div v-if="searchResults.length > 0 && aggregateByTitleAuthor" class="stack">
        <article
          v-for="group in aggregatedResults"
          :key="group.key"
          class="card search-result-card"
          :class="{ 'search-result-card-exact': isExactTitleMatch(group.name, activeSearchQuery) }"
        >
          <div class="search-result-cover">
            <BookCoverCard
              :name="group.name"
              :author="group.author"
              type="ONLINE"
              :cover-url="group.coverUrl"
              compact
            />
          </div>
          <div class="search-result-body">
            <div class="row" style="gap: 8px">
              <strong style="font-size: 1rem">{{ group.name }}</strong>
              <span
                v-if="isExactTitleMatch(group.name, activeSearchQuery)"
                class="badge badge-ok"
              >
                精确匹配
              </span>
              <span
                class="badge"
                :class="group.sourceCount > 1 ? 'badge-public' : 'badge-muted'"
              >
                {{ group.sourceCount }} 个源可用
              </span>
              <span
                v-if="group.primary.sourceScope"
                class="badge"
                :class="group.primary.sourceScope === 'PUBLIC' ? 'badge-public' : 'badge-private'"
              >
                {{ formatSourceScopeLabel(group.primary.sourceScope) }}
              </span>
              <span class="badge">{{ group.primary.sourceName }}</span>
              <span v-if="group.primary.latencyMs !== null && group.primary.latencyMs !== undefined" class="muted" style="font-size: 0.78rem">
                {{ group.primary.latencyMs }} ms
              </span>
              <span
                v-if="group.primary.healthScore !== null && group.primary.healthScore !== undefined"
                class="muted"
                style="font-size: 0.78rem"
                :style="{ color: healthColor(group.primary.healthScore) }"
              >
                健康 {{ group.primary.healthScore.toFixed(0) }}
              </span>
            </div>
            <div class="muted" style="font-size: 0.85rem">
              作者：{{ cleanAuthorDisplay(group.author) || '未知' }}
              <template v-if="group.latestChapter"> · 最新：{{ group.latestChapter }}</template>
            </div>
            <p v-if="group.intro" class="search-intro">{{ group.intro }}</p>

            <div v-if="group.alternates.length > 0 && expandedGroupKeys.has(group.key)" class="search-alt-sources">
              <div
                v-for="alt in group.alternates"
                :key="alt.key"
                class="search-alt-pill"
                :title="alt.latestChapter ? `最新：${alt.latestChapter}` : undefined"
              >
                <span
                  v-if="alt.sourceScope"
                  class="badge"
                  :class="alt.sourceScope === 'PUBLIC' ? 'badge-public' : 'badge-private'"
                >
                  {{ formatSourceScopeLabel(alt.sourceScope) }}
                </span>
                <span class="search-alt-name">{{ alt.sourceName }}</span>
                <span v-if="alt.latencyMs !== null && alt.latencyMs !== undefined" class="muted">
                  {{ alt.latencyMs }}ms
                </span>
                <span
                  v-if="alt.healthScore !== null && alt.healthScore !== undefined"
                  :style="{ color: healthColor(alt.healthScore) }"
                >
                  健康 {{ alt.healthScore.toFixed(0) }}
                </span>
                <button
                  type="button"
                  class="btn-ghost btn-xs"
                  :disabled="addingKey === alt.key || addedKeys.has(alt.key)"
                  @click="addResultToBookshelf(alt)"
                >
                  {{ addedKeys.has(alt.key) ? '已在书架' : addingKey === alt.key ? '添加中...' : '选此源' }}
                </button>
              </div>
            </div>
          </div>
          <div class="search-result-actions">
            <button
              v-if="group.alternates.length > 0"
              type="button"
              class="btn-ghost btn-sm"
              :aria-expanded="expandedGroupKeys.has(group.key)"
              @click="toggleGroupExpanded(group.key)"
            >
              {{ expandedGroupKeys.has(group.key) ? '收起备选源' : `备选源 (${group.alternates.length})` }}
            </button>
            <button
              type="button"
              class="btn-sm"
              :disabled="addingKey === group.primary.key || addedKeys.has(group.primary.key)"
              @click="addResultToBookshelf(group.primary)"
            >
              {{ addedKeys.has(group.primary.key) ? '已在书架' : addingKey === group.primary.key ? '添加中...' : '加入书架' }}
            </button>
          </div>
        </article>
      </div>

      <div v-else-if="searchResults.length > 0" class="stack">
        <article
          v-for="item in sortedSearchResults"
          :key="item.key"
          class="card search-result-card"
          :class="{ 'search-result-card-exact': isExactTitleMatch(item.name, activeSearchQuery) }"
        >
          <div class="search-result-cover">
            <BookCoverCard
              :name="item.name"
              :author="cleanAuthorDisplay(item.author)"
              type="ONLINE"
              :cover-url="item.coverUrl"
              compact
            />
          </div>
          <div class="search-result-body">
            <div class="row" style="gap: 8px">
              <strong style="font-size: 1rem">{{ item.name }}</strong>
              <span
                v-if="isExactTitleMatch(item.name, activeSearchQuery)"
                class="badge badge-ok"
              >
                精确匹配
              </span>
              <span v-if="item.sourceScope" class="badge" :class="item.sourceScope === 'PUBLIC' ? 'badge-public' : 'badge-private'">
                {{ formatSourceScopeLabel(item.sourceScope) }}
              </span>
              <span class="badge">{{ item.sourceName }}</span>
              <span v-if="item.latencyMs !== null && item.latencyMs !== undefined" class="muted" style="font-size: 0.78rem">
                {{ item.latencyMs }} ms
              </span>
              <span
                v-if="item.healthScore !== null && item.healthScore !== undefined"
                class="muted"
                style="font-size: 0.78rem"
                :style="{ color: healthColor(item.healthScore) }"
              >
                健康 {{ item.healthScore.toFixed(0) }}
              </span>
            </div>
            <div class="muted" style="font-size: 0.85rem">
              作者：{{ cleanAuthorDisplay(item.author) || '未知' }}
              <template v-if="item.latestChapter"> · 最新：{{ item.latestChapter }}</template>
            </div>
            <p v-if="item.intro" class="search-intro">{{ item.intro }}</p>
          </div>
          <div class="search-result-actions">
            <button
              type="button"
              class="btn-sm"
              :disabled="addingKey === item.key || addedKeys.has(item.key)"
              @click="addResultToBookshelf(item)"
            >
              {{ addedKeys.has(item.key) ? '已在书架' : addingKey === item.key ? '添加中...' : '加入书架' }}
            </button>
          </div>
        </article>
      </div>

      <div v-if="canContinueSearch" class="search-continue-bar">
        <button type="button" class="btn-ghost" @click="continueSearch">
          {{ continueSearchLabel }}
        </button>
      </div>

      <div v-if="!searching && searchDone && searchResults.length === 0" class="card empty-state">
        <p class="muted" style="margin: 0">
          <template v-if="canContinueSearch">
            本批暂未命中结果，可点击上方「{{ continueSearchLabel }}」继续检索后续书源。
          </template>
          <template v-else>
            没有找到相关书籍。可以换个关键词试试，或前往「书源」页确认已添加并启用可用书源。
          </template>
        </p>
      </div>
    </template>

    <!-- Explore Tab -->
    <SourcesExploreTab v-else-if="activeTab === 'explore'" />

    <!-- Subscriptions Tab -->
    <SourcesSubscriptionsTab v-else-if="activeTab === 'subscriptions'" />

    <!-- Manage Tab -->
    <template v-else>
      <div class="card toolbar-card">
        <div class="pill-group sources-scope-pills" role="tablist" aria-label="书源范围">
          <button
            type="button"
            class="pill"
            :class="{ active: manageScope === 'PRIVATE' }"
            @click="manageScope = 'PRIVATE'"
          >
            我的私有源 (PRIVATE · {{ sourcesStore.privateSources.length }})
          </button>
          <button
            type="button"
            class="pill"
            :class="{ active: manageScope === 'PUBLIC' }"
            @click="manageScope = 'PUBLIC'"
          >
            公共书源池 (PUBLIC · {{ sourcesStore.publicSources.length }})
          </button>
        </div>

        <div class="row sources-manage-controls" style="gap: 8px">
          <input
            v-model="sourceFilter"
            type="search"
            enterkeyhint="search"
            autocapitalize="off"
            autocorrect="off"
            autocomplete="off"
            placeholder="筛选名称/域名/分组..."
            class="sources-filter-input"
          />
          <button
            v-if="canEditCurrentScope && displayedSources.length > 0"
            type="button"
            class="btn-ghost btn-sm"
            @click="exportScopeBatch"
          >
            导出 JSON
          </button>
          <button
            v-if="canEditCurrentScope"
            type="button"
            class="btn-sm"
            @click="openImportModal(manageScope)"
          >
            导入 JSON
          </button>
        </div>
      </div>

      <div v-if="canEditCurrentScope" class="card probe-toolbar-card stack">
        <div class="row" style="justify-content: space-between; gap: 8px">
          <div class="row" style="gap: 8px">
            <strong style="font-size: 0.94rem">测活与自动维护</strong>
            <span v-if="currentProbeSummary" class="muted" style="font-size: 0.78rem">
              启用 {{ currentProbeSummary.enabled }} / {{ currentProbeSummary.total }}
              · 正常 {{ currentProbeSummary.healthy }}
              · 异常 {{ currentProbeSummary.failing }}
              · 自动停用 {{ currentProbeSummary.autoDisabled }}
              · 未测 {{ currentProbeSummary.neverChecked }}
            </span>
          </div>
          <div class="row probe-actions-row" style="gap: 8px">
            <button
              type="button"
              class="btn-sm"
              :disabled="isAnyProbeBusy || displayedSources.length === 0"
              @click="runBatchProbe"
            >
              {{ sourcesStore.probing ? '测活中...' : '一键测活' }}
            </button>
            <button
              type="button"
              class="btn-ghost btn-sm"
              :disabled="isAnyProbeBusy || displayedSources.length === 0"
              @click="runFullPoolProbe"
            >
              {{
                currentFullProbeRunning && !currentFullProbeIsRecovery
                  ? '体检中...'
                  : sourcesStore.startingFullProbe && sourcesStore.startingFullProbeMode === 'full'
                    ? '启动中...'
                    : '全池体检'
              }}
            </button>
            <button
              type="button"
              class="btn-ghost btn-sm"
              :disabled="isAnyProbeBusy || autoDisabledCount === 0"
              title="仅复测自动停用的书源（恢复成功自动重新启用），不会触碰手动停用的书源"
              @click="runRecoveryProbe"
            >
              {{
                currentRecoveryProbeRunning
                  ? '回血中...'
                  : sourcesStore.startingFullProbe && sourcesStore.startingFullProbeMode === 'recovery'
                    ? '启动中...'
                    : `回血复测 (${autoDisabledCount})`
              }}
            </button>
          </div>
        </div>

        <div class="row probe-controls-row">
          <label class="field-inline">
            <span class="muted">关键词</span>
            <input
              v-model="probeKeyword"
              type="text"
              maxlength="32"
              placeholder="星"
              class="probe-keyword-input"
              aria-label="测活关键词"
            />
          </label>
          <label class="check-label">
            <input v-model="probeAutoDisable" type="checkbox" />
            <span>连续失败自动停用</span>
          </label>
          <label class="field-inline">
            <span class="muted">阈值</span>
            <input
              v-model.number="probeThreshold"
              type="number"
              inputmode="numeric"
              min="1"
              max="10"
              step="1"
              class="probe-threshold-input"
              :disabled="!probeAutoDisable"
              aria-label="连续失败自动停用阈值"
            />
            <span class="muted">次</span>
          </label>
        </div>

        <div v-if="sourcesStore.automationStatus" class="probe-meta-line muted">
          后台自动维护：
          自动同步 {{ sourcesStore.automationStatus.autoSyncEnabled ? '已开启' : '未开启' }}
          <template v-if="sourcesStore.automationStatus.lastSyncTickAt">
            （最近 {{ formatRelativeTime(sourcesStore.automationStatus.lastSyncTickAt) }}）
          </template>
          · 自动测活
          <template v-if="sourcesStore.automationStatus.autoProbeEnabled">
            已开启（每 {{ sourcesStore.automationStatus.autoProbeIntervalHours }} 小时，连续失败 {{ sourcesStore.automationStatus.autoProbeFailureThreshold }} 次停用）
          </template>
          <template v-else>未开启</template>
          <template v-if="sourcesStore.automationStatus.lastProbeAt">
            （最近 {{ formatRelativeTime(sourcesStore.automationStatus.lastProbeAt) }}）
          </template>
        </div>

        <div v-if="currentFullProbeStatus" class="full-probe-progress-box stack">
          <div class="row" style="justify-content: space-between; gap: 8px">
            <div class="row" style="gap: 8px; font-size: 0.84rem">
              <span v-if="currentFullProbeStatus.running" class="pulse-dot" />
              <strong>
                {{
                  currentFullProbeStatus.running
                    ? currentFullProbeStatus.cancelled
                      ? `${currentFullProbeIsRecovery ? '回血复测' : '全池体检'}停止中`
                      : `${currentFullProbeIsRecovery ? '回血复测' : '全池体检'}进行中`
                    : currentFullProbeStatus.cancelled
                      ? `${currentFullProbeIsRecovery ? '回血复测' : '全池体检'}已停止`
                      : currentFullProbeStatus.errorMessage
                        ? `${currentFullProbeIsRecovery ? '回血复测' : '全池体检'}异常`
                        : `${currentFullProbeIsRecovery ? '回血复测' : '全池体检'}已完成`
                }}
              </strong>
              <span class="muted">
                {{ currentFullProbeStatus.processed }} / {{ currentFullProbeStatus.total }}（{{ currentFullProbeProgress.pct }}%）
              </span>
            </div>
            <button
              v-if="currentFullProbeStatus.running"
              type="button"
              class="btn-danger btn-xs"
              :disabled="sourcesStore.cancellingFullProbe || currentFullProbeStatus.cancelled"
              @click="stopFullPoolProbe"
            >
              {{
                sourcesStore.cancellingFullProbe || currentFullProbeStatus.cancelled
                  ? '停止中...'
                  : currentFullProbeIsRecovery
                    ? '停止复测'
                    : '停止体检'
              }}
            </button>
            <button
              v-else
              type="button"
              class="btn-ghost btn-xs"
              :aria-label="currentFullProbeIsRecovery ? '关闭回血复测进度' : '关闭体检进度'"
              @click="sourcesStore.clearFullProbeStatus(manageScope)"
            >
              收起
            </button>
          </div>

          <div
            class="progress-bar progress-bar-lg"
            role="progressbar"
            :aria-valuenow="currentFullProbeProgress.pct"
            aria-valuemin="0"
            aria-valuemax="100"
            :aria-label="currentFullProbeIsRecovery ? '回血复测进度' : '全池体检进度'"
          >
            <div
              class="progress-fill"
              :style="{ width: `${currentFullProbeProgress.pct}%` }"
            />
          </div>

          <div class="probe-meta-line muted">
            {{ currentFullProbeProgress.summaryText }}
            <template v-if="!currentFullProbeStatus.running && currentFullProbeIsRecovery && currentRecoveryUnrecoveredCount > 0">
              · 未恢复详情：空结果 {{ currentFullProbeStatus.empty }} · 超时 {{ currentFullProbeStatus.timeout }} · SSRF {{ currentFullProbeStatus.ssrfBlocked }} · 失败 {{ currentFullProbeStatus.error }}
            </template>
          </div>
        </div>

        <StatusBanner
          v-if="currentProbeResult"
          :kind="currentProbeResult.error > 0 || currentProbeResult.ssrfBlocked > 0 || currentProbeResult.timeout > 0 || currentProbeResult.autoDisabledCount > 0 ? 'warning' : 'success'"
          :title="`测活完成（${currentProbeResult.total} 条 · ${currentProbeResult.elapsedMs}ms）`"
          :message="formatProbeResultBanner(currentProbeResult)"
          dismissible
          @dismiss="sourcesStore.clearLastProbeResult(manageScope)"
        />
      </div>

      <div class="pill-group probe-status-filter" role="group" aria-label="按测活状态筛选">
        <button
          v-for="opt in PROBE_FILTER_OPTIONS"
          :key="opt.value"
          type="button"
          class="pill"
          :class="{ active: probeStatusFilter === opt.value }"
          :aria-pressed="probeStatusFilter === opt.value"
          @click="probeStatusFilter = opt.value"
        >
          {{ opt.label }} ({{ probeFilterCounts[opt.value] }})
        </button>
      </div>

      <StatusBanner
        v-if="manageScope === 'PUBLIC' && !auth.isAdmin"
        kind="info"
        message="公共书源池由管理员统一维护，普通用户为只读使用。如需添加个人书源，请切换到「我的私有源」。"
      />
      <StatusBanner
        v-if="sourcesStore.error"
        kind="error"
        :message="sourcesStore.error"
        dismissible
        @dismiss="sourcesStore.error = ''"
      />
      <StatusBanner
        v-if="sourcesStore.notice"
        kind="info"
        :message="sourcesStore.notice"
        dismissible
        @dismiss="sourcesStore.notice = ''"
      />
      <StatusBanner
        v-if="actionNotice"
        kind="success"
        :message="actionNotice"
        dismissible
        @dismiss="actionNotice = ''"
      />

      <div v-if="sourcesStore.loading" class="card stack">
        <div class="skeleton-line" />
        <div class="skeleton-line" />
        <div class="skeleton-line" style="width: 75%" />
      </div>

      <div v-else-if="filteredSources.length === 0" class="card empty-state">
        <template v-if="displayedSources.length > 0">
          <p class="muted" style="margin: 0">没有匹配当前筛选条件的书源。</p>
        </template>
        <template v-else-if="manageScope === 'PUBLIC' && !auth.isAdmin">
          <h3 style="margin: 0 0 6px">暂无公共书源</h3>
          <p class="muted" style="margin: 0">暂无公共书源，请联系管理员添加。</p>
        </template>
        <template v-else>
          <h3 style="margin: 0 0 6px">
            {{ manageScope === 'PUBLIC' ? '公共书源池为空' : '尚未添加私有书源' }}
          </h3>
          <p class="muted" style="margin: 0 0 14px">
            项目仓库不预置任何书源，请自行导入合法合规的 Legado 3.0 JSON 书源配置。
          </p>
          <button v-if="canEditCurrentScope" type="button" @click="openImportModal(manageScope)">
            导入 Legado JSON
          </button>
        </template>
      </div>

      <div v-else class="stack">
        <article v-for="src in filteredSources" :key="src.id" class="card source-card">
          <div class="source-main">
            <div class="row" style="gap: 8px">
              <strong>{{ src.name }}</strong>
              <span class="badge" :class="src.scope === 'PUBLIC' ? 'badge-public' : 'badge-private'">
                {{ src.scope }}
              </span>
              <span v-if="src.groupName" class="badge">{{ src.groupName }}</span>
              <span
                class="badge"
                :class="probeMeta(src).badgeClass"
                :title="canEditCurrentScope && probeMeta(src).isFailing && src.lastCheckError ? src.lastCheckError : undefined"
              >
                {{ probeBadgeLabel(src) }}
              </span>
              <span v-if="!src.enabled && !probeMeta(src).isAutoDisabled" class="badge badge-warn">已停用</span>
              <span v-if="src.failStreak > 0" class="badge badge-danger">连续失败 {{ src.failStreak }}</span>
            </div>
            <div class="muted ellipsis" style="font-size: 0.84rem">{{ src.sourceUrl }}</div>
            <div
              v-if="canEditCurrentScope && probeMeta(src).isFailing && src.lastCheckError"
              class="probe-error-detail"
              :title="src.lastCheckError"
            >
              测活异常：{{ src.lastCheckError }}
              <template v-if="src.consecutiveCheckFailures && src.consecutiveCheckFailures > 0">
                （连续失败 {{ src.consecutiveCheckFailures }} 次）
              </template>
            </div>
            <div class="source-metrics">
              <div class="health-bar-wrap">
                <span class="muted" style="font-size: 0.78rem">健康度</span>
                <div class="health-bar">
                  <div
                    class="health-fill"
                    :style="{
                      width: `${Math.max(0, Math.min(100, src.healthScore))}%`,
                      background: healthColor(src.healthScore),
                    }"
                  />
                </div>
                <span style="font-size: 0.78rem; font-weight: 600" :style="{ color: healthColor(src.healthScore) }">
                  {{ src.healthScore.toFixed(0) }}
                </span>
              </div>
              <span class="muted" style="font-size: 0.78rem">平均延迟 {{ src.avgLatencyMs }} ms</span>
            </div>
          </div>

          <div class="row source-card-actions" style="gap: 6px; flex-wrap: wrap">
            <button
              v-if="canEditCurrentScope && probeMeta(src).isAutoDisabled"
              type="button"
              class="btn-xs"
              @click="reEnableSource(src)"
            >
              重新启用
            </button>
            <button
              v-if="canEditCurrentScope"
              type="button"
              class="btn-ghost btn-xs"
              :disabled="isAnyProbeBusy"
              @click="runSingleProbe(src)"
            >
              {{ sourcesStore.probingSourceId === src.id ? '测活中...' : '测活' }}
            </button>
            <button
              v-if="canEditCurrentScope"
              type="button"
              class="btn-ghost btn-xs"
              @click="debugSource = src"
            >
              调试
            </button>
            <button
              type="button"
              class="btn-ghost btn-xs"
              @click="stateSource = src"
            >
              凭据
            </button>
            <button
              v-if="canEditCurrentScope && !probeMeta(src).isAutoDisabled"
              type="button"
              class="btn-ghost btn-xs"
              @click="sourcesStore.toggleEnabled(src)"
            >
              {{ src.enabled ? '停用' : '启用' }}
            </button>
            <button
              v-if="canEditCurrentScope"
              type="button"
              class="btn-ghost btn-xs"
              @click="openEditModal(src)"
            >
              编辑
            </button>
            <button
              v-if="canEditCurrentScope"
              type="button"
              class="btn-ghost btn-xs"
              @click="exportSingle(src)"
            >
              导出
            </button>
            <button
              v-if="canEditCurrentScope"
              type="button"
              class="btn-danger btn-xs"
              @click="confirmDeleteSource = src"
            >
              删除
            </button>
          </div>
        </article>
      </div>
    </template>

    <!-- Import JSON Modal -->
    <Teleport to="body">
      <div v-if="importModalOpen" class="modal-backdrop" @click.self="importModalOpen = false">
        <div class="card modal-card modal-wide stack" role="dialog" aria-modal="true" aria-label="导入书源 JSON">
          <div class="row" style="justify-content: space-between">
            <h3 style="margin: 0">导入 Legado 3.0 书源 JSON</h3>
            <button type="button" class="btn-icon" aria-label="关闭" @click="importModalOpen = false">×</button>
          </div>
          <p class="muted" style="margin: 0; font-size: 0.85rem">
            支持单个书源 JSON 对象或书源数组；可粘贴文本或选择本地 `.json` 文件。
          </p>
          <div class="row">
            <select v-model="importScope">
              <option value="PRIVATE">PRIVATE（我的私有源）</option>
              <option v-if="auth.isAdmin" value="PUBLIC">PUBLIC（全站公共源池）</option>
            </select>
            <label class="btn-ghost btn-sm file-btn">
              选择 JSON 文件
              <input type="file" accept=".json,application/json" hidden @change="handleImportFile" />
            </label>
          </div>
          <textarea
            v-model="importJson"
            rows="10"
            autocapitalize="off"
            autocorrect="off"
            spellcheck="false"
            class="mono-input"
            placeholder='[{"bookSourceName":"示例源","bookSourceUrl":"https://example.com"}]'
          />
          <StatusBanner v-if="importError" kind="error" :message="importError" />
          <div class="row" style="justify-content: flex-end">
            <button type="button" class="btn-ghost" :disabled="importing" @click="importModalOpen = false">取消</button>
            <button type="button" :disabled="importing || !importJson.trim()" @click="submitImport">
              {{ importing ? '导入中...' : '校验并导入' }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>

    <!-- Edit Source Modal -->
    <Teleport to="body">
      <div v-if="editingSource" class="modal-backdrop" @click.self="editingSource = null">
        <div class="card modal-card modal-wide stack" role="dialog" aria-modal="true" aria-label="编辑书源">
          <div class="row" style="justify-content: space-between">
            <h3 style="margin: 0">编辑书源：{{ editingSource.name }}</h3>
            <button type="button" class="btn-icon" aria-label="关闭" @click="editingSource = null">×</button>
          </div>
          <div class="row">
            <input v-model="editName" placeholder="书源名称" style="flex: 1" />
            <input v-model="editGroup" placeholder="分组（可选）" />
          </div>
          <input v-model="editUrl" placeholder="书源 URL" />
          <textarea
            v-model="editRawJson"
            rows="10"
            autocapitalize="off"
            autocorrect="off"
            spellcheck="false"
            class="mono-input"
          />
          <StatusBanner v-if="editError" kind="error" :message="editError" />
          <div class="row" style="justify-content: flex-end">
            <button type="button" class="btn-ghost" :disabled="savingEdit" @click="editingSource = null">取消</button>
            <button type="button" :disabled="savingEdit" @click="saveEdit">
              {{ savingEdit ? '保存中...' : '保存变更' }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>

    <!-- Delete source confirm -->
    <Teleport to="body">
      <div v-if="confirmDeleteSource" class="modal-backdrop" @click.self="confirmDeleteSource = null">
        <div class="card modal-card" role="dialog" aria-modal="true" aria-label="确认删除书源">
          <h3 style="margin: 0 0 8px">删除书源</h3>
          <p class="muted" style="margin: 0 0 16px">
            确定删除书源「{{ confirmDeleteSource.name }}」（{{ confirmDeleteSource.scope }}）吗？
          </p>
          <div class="row" style="justify-content: flex-end">
            <button type="button" class="btn-ghost" @click="confirmDeleteSource = null">取消</button>
            <button type="button" class="btn-danger" @click="confirmRemoveSource">确认删除</button>
          </div>
        </div>
      </div>
    </Teleport>

    <!-- Source Debug Modal -->
    <SourceDebugModal :source="debugSource" @close="debugSource = null" />

    <!-- Per-user Encrypted Source State Modal -->
    <SourceStateModal :source="stateSource" @close="stateSource = null" />
  </section>
</template>
