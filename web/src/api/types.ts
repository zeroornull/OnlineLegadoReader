export type UserRole = 'ADMIN' | 'USER'
export type SourceScope = 'PUBLIC' | 'PRIVATE'
export type BookType = 'ONLINE' | 'LOCAL_TXT' | 'LOCAL_EPUB'

export interface UserProfile {
  id: number
  username: string
  role: UserRole
  quotaBytes: number
}

export interface AuthResponse {
  token: string
  user: UserProfile
}

export interface ChangePasswordPayload {
  currentPassword: string
  newPassword: string
}

export interface HealthResponse {
  status: string
  version: string
  dbType: string
  timestamp: number
}

export interface InviteCodeDto {
  code: string
  maxUses: number
  usedCount: number
  expiresAt: number | null
}

export interface BookSourceDto {
  id: number
  scope: SourceScope
  ownerId: number | null
  sourceUrl: string
  name: string
  groupName: string | null
  enabled: boolean
  healthScore: number
  avgLatencyMs: number
  failStreak: number
  updatedAt: number
  lastCheckedAt?: number | null
  lastCheckStatus?: SourceProbeStatus | null
  lastCheckError?: string | null
  lastCheckLatencyMs?: number | null
  consecutiveCheckFailures?: number
  autoDisabledAt?: number | null
}

/** Optional extended DTO returned by GET /api/sources/{id} (app-api integration pass). */
export interface BookSourceDetailDto extends BookSourceDto {
  rawJson: string
}

export interface CreateSourcePayload {
  scope: SourceScope
  sourceUrl: string
  name: string
  groupName?: string
  rawJson: string
  enabled?: boolean
}

/** Optional PATCH /api/sources/{id} payload (app-api integration pass). */
export interface UpdateSourcePayload {
  scope?: SourceScope
  sourceUrl?: string
  name?: string
  groupName?: string | null
  rawJson?: string
  enabled?: boolean
}

export interface ImportSourcesResult {
  imported: number
  skipped: number
  failed: number
  sources: BookSourceDto[]
}

export interface BookshelfItemDto {
  bookId: number
  name: string
  author: string
  type: BookType
  groupName: string
  progressChapterIdx: number
  progressCfi: string | null
  progressPct: number
  progressTextPos: number
  lastReadAt: number
  hasUpdate: boolean
  coverUrl?: string | null
  latestChapter?: string | null
  sourceId?: number | null
  intro?: string | null
}

/** Optional POST /api/bookshelf payload to add an online book from search results. */
export interface AddBookshelfPayload {
  bookId?: number
  sourceId?: number | null
  bookUrl?: string | null
  name: string
  author?: string
  coverUrl?: string | null
  intro?: string | null
  latestChapter?: string | null
  groupName?: string
}

export interface UpdateProgressPayload {
  bookId: number
  chapterIdx?: number
  cfi?: string | null
  pct?: number
  textPos?: number
}

/** Optional GET /api/books/{id} contract (app-api integration pass). */
export interface BookDetailDto {
  id: number
  type: BookType
  name: string
  author: string
  sourceId?: number | null
  bookUrl?: string | null
  coverUrl?: string | null
  intro?: string | null
  latestChapter?: string | null
  chapterCount?: number | null
  updatedAt: number
}

/** Unified chapter metadata for online books and local TXT books. */
export interface ChapterMetaDto {
  index: number
  title: string
  url?: string | null
  startLine?: number
  endLine?: number
  isVip?: boolean
}

/** Unified chapter content DTO (plain text only; never raw HTML). */
export interface ChapterContentDto {
  index: number
  title: string
  content: string
  paragraphs?: string[]
  sourceName?: string | null
  cached?: boolean
  fallbackUsed?: boolean
  fallbackSourceName?: string | null
  fallbackReason?: string | null
  originalSourceName?: string | null
}

export interface LocalBookDto {
  id: number
  type: 'LOCAL_TXT' | 'LOCAL_EPUB'
  name: string
  author: string
  fileSize: number
  updatedAt: number
  coverUrl?: string | null
}

export interface TxtChapterMeta {
  index: number
  title: string
  startLine: number
  endLine: number
  byteStart?: number
  byteEnd?: number
  charCount?: number
}

export interface TxtChapterContent {
  index: number
  title: string
  content: string
}

/** Optional bookmark contracts (app-api integration pass). */
export interface BookmarkDto {
  id: number
  bookId: number
  chapterIdx: number
  locator: string
  excerpt?: string | null
  note?: string | null
  createdAt: number
}

export interface CreateBookmarkPayload {
  chapterIdx: number
  locator: string
  excerpt?: string | null
  note?: string | null
}

export interface SearchResultItem {
  key: string
  bookId?: number
  sourceId?: number | null
  sourceName: string
  sourceScope?: SourceScope
  bookUrl?: string | null
  name: string
  author: string
  coverUrl?: string | null
  intro?: string | null
  latestChapter?: string | null
  kind?: string | null
  latencyMs?: number | null
  healthScore?: number | null
}

export interface SearchStatusEvent {
  query?: string
  activeSources?: number
  sourceName?: string
  sourceId?: number
  latencyMs?: number
  message?: string
  error?: string
}

export interface SearchDoneEvent {
  query?: string
  resultCount?: number
  elapsedMs?: number
  totalSources?: number
  succeededSources?: number
  failedSources?: number
  skippedSources?: number
  poolTotal?: number
  offset?: number
  remainingSources?: number
  hasMore?: boolean
  nextOffset?: number | null
  timedOutBudget?: boolean
  cached?: boolean
}

export interface StreamSearchOptions {
  signal?: AbortSignal
  offset?: number
  limit?: number
  budgetMs?: number
}

export interface ApiErrorInit {
  status: number
  message: string
  detail?: string
}

export class ApiError extends Error {
  readonly status: number
  readonly detail?: string

  constructor(init: ApiErrorInit) {
    super(init.message)
    this.name = 'ApiError'
    this.status = init.status
    this.detail = init.detail
  }

  /** True when an optional integration endpoint is not wired yet on the backend. */
  get isOptionalUnavailable(): boolean {
    return this.status === 404 || this.status === 405 || this.status === 501
  }

  /** True when the backend reports an unconfigured or temporarily disabled feature (e.g. encryption key missing). */
  get isServiceUnavailable(): boolean {
    return this.status === 503
  }

  get isUnauthorized(): boolean {
    return this.status === 401
  }
}

export function isOptionalEndpointError(err: unknown): boolean {
  return err instanceof ApiError && err.isOptionalUnavailable
}

export function isServiceUnavailableError(err: unknown): boolean {
  return err instanceof ApiError && err.isServiceUnavailable
}

// ---------- Phase 2 Contracts ----------

export type SourceDebugStage = 'FULL' | 'SEARCH' | 'EXPLORE' | 'BOOK_INFO' | 'TOC' | 'CONTENT'

export interface SourceDebugRequest {
  stage: SourceDebugStage
  keyword?: string
  url?: string
  page?: number
}

export interface SourceDebugStepDto {
  stage: string
  stepName: string
  ok: boolean
  elapsedMs: number
  requestMethod?: string | null
  requestUrl?: string | null
  statusCode?: number | null
  detectedCharset?: string | null
  rawPreview?: string | null
  extractedSummary?: string | null
  matchedCount?: number | null
  sampleItems?: string[] | null
  jsLogs?: string[] | null
  errorMessage?: string | null
}

export interface SourceDebugResponse {
  sourceId: number
  sourceName: string
  ok: boolean
  steps: SourceDebugStepDto[]
  truncated?: boolean
  totalBytes?: number | null
  extractedSummary?: string | null
}

export interface ExploreCategoryDto {
  title: string
  url: string
  isHeader?: boolean
}

export interface ExploreCategoriesResponse {
  sourceId: number
  categories: ExploreCategoryDto[]
}

export interface SourceSubscriptionDto {
  id: number
  scope: SourceScope
  ownerId?: number | null
  name: string
  subscriptionUrl: string
  enabled: boolean
  syncIntervalMinutes: number
  lastSyncedAt?: number | null
  lastStatus?: string | null
  lastError?: string | null
  lastAddedCount?: number
  lastUpdatedCount?: number
}

export interface CreateSubscriptionPayload {
  scope?: SourceScope
  name: string
  subscriptionUrl: string
  enabled?: boolean
  syncIntervalMinutes?: number
}

export interface UpdateSubscriptionPayload {
  name?: string
  subscriptionUrl?: string
  enabled?: boolean
  syncIntervalMinutes?: number
}

export interface SubscriptionSyncResult {
  added: number
  updated: number
  unchanged: number
  removedCandidates: number
  invalidCount: number
}

export interface ApiKeyDto {
  id: number
  name: string
  keyPrefix: string
  scopes: string[]
  createdAt?: number | null
  expiresAt?: number | null
  lastUsedAt?: number | null
  revoked?: boolean
}

export interface CreateApiKeyPayload {
  name: string
  scopes: string[]
  ttlDays?: number | null
}

export interface CreateApiKeyResponse {
  apiKey: ApiKeyDto
  plaintextKey: string
}

export interface UserSourceStateDto {
  sourceId: number
  configured?: boolean
  hasCookies: boolean
  hasLoginHeader: boolean
  cookieKeys?: string[]
  variableKeys: string[]
  updatedAt?: number | null
}

export interface UpdateUserSourceStatePayload {
  cookies?: string | null
  loginHeader?: string | null
  variables?: Record<string, string> | null
}

export interface SwitchCandidateDto {
  sourceId: number
  sourceName: string
  sourceScope?: SourceScope
  bookUrl: string
  name: string
  author?: string
  latestChapter?: string | null
  coverUrl?: string | null
  healthScore?: number | null
  latencyMs?: number | null
  matchRank?: number | null
  chapterCount?: number | null
  matchScore?: number | null
}

export interface SwitchSourcePayload {
  sourceId: number
  bookUrl: string
  sourceName?: string
  latestChapter?: string | null
  coverUrl?: string | null
}

export interface CheckUpdateItemDto {
  bookId: number
  status: string
  latestChapter?: string | null
  chapterCount?: number | null
  error?: string | null
}

export interface CheckUpdatesResult {
  checked: number
  updated: number
  skipped?: number
  failed?: number
  items?: CheckUpdateItemDto[]
}

export interface DiagnosticsCacheStats {
  l1HitCount: number
  l1MissCount: number
  l1EvictionCount: number
  l2HitCount: number
  l2MissCount: number
  l2EntryCount: number
  l2TotalBytes: number
  tocL1HitCount: number
  tocL1MissCount: number
}

export interface SourceHealthDto {
  sourceId: string
  successCount: number
  failureCount: number
  failStreak: number
  timeoutCount: number
  avgLatencyMs: number
  p50LatencyMs: number
  p95LatencyMs: number
  healthScore: number
  circuitState: string
  circuitOpenUntilMs: number
}

export interface DiagnosticsActiveEnv {
  dbType?: string
  webviewEnabled?: boolean
  encryptedStateEnabled?: boolean
  [key: string]: unknown
}

export interface AdminDiagnosticsResponse {
  cache: DiagnosticsCacheStats
  sources: SourceHealthDto[]
  activeEnv: DiagnosticsActiveEnv
}

// ---------- Phase 3 Contracts ----------

export type HighlightColor = 'amber' | 'green' | 'blue' | 'pink' | 'purple'

export interface HighlightDto {
  id: number
  bookId: number
  chapterIdx: number
  startLocator: string
  endLocator?: string | null
  excerpt: string
  note?: string | null
  color: HighlightColor
  createdAt: number
  updatedAt: number
}

export interface CreateHighlightPayload {
  chapterIdx: number
  startLocator: string
  endLocator?: string | null
  excerpt: string
  note?: string | null
  color: HighlightColor
}

export interface UpdateHighlightPayload {
  note?: string | null
  color?: HighlightColor
}

export interface ReadingStatsHeartbeatPayload {
  bookId: number
  deltaSeconds: number
  deltaChapters?: number
  deltaChars?: number
}

export interface ReadingStatsDailyDto {
  date: string
  durationSeconds: number
  chaptersRead: number
  charsRead: number
}

export interface ReadingStatsTopBookDto {
  bookId: number
  title: string
  author: string
  durationSeconds: number
  chaptersRead: number
}

export interface ReadingStatsSummaryDto {
  totalSeconds: number
  totalChapters: number
  totalChars: number
  streakDays: number
  activeBooks: number
  daily: ReadingStatsDailyDto[]
  topBooks: ReadingStatsTopBookDto[]
}

// ---------- Phase 4: Book Source Probe & Automation ----------

export type SourceProbeStatus = 'OK' | 'EMPTY' | 'ERROR' | 'TIMEOUT' | 'SSRF_BLOCKED'

export interface SourceProbeRequest {
  scope: SourceScope
  sourceIds?: number[]
  keyword?: string
  autoDisable?: boolean
  failureThreshold?: number
}

export interface SourceProbeSingleRequest {
  keyword?: string
  autoDisable?: boolean
  failureThreshold?: number
}

export interface SourceProbeItemDto {
  sourceId: number
  sourceName: string
  status: SourceProbeStatus
  matchedCount: number
  latencyMs: number
  error: string | null
  consecutiveFailures: number
  autoDisabled: boolean
  enabled: boolean
}

export interface SourceProbeResponse {
  total: number
  ok: number
  empty: number
  timeout: number
  ssrfBlocked: number
  error: number
  autoDisabledCount: number
  elapsedMs: number
  items: SourceProbeItemDto[]
}

export interface SourceProbeSummaryDto {
  total: number
  enabled: number
  autoDisabled: number
  healthy: number
  failing: number
  neverChecked: number
}

export interface SourceAutomationStatusDto {
  autoSyncEnabled: boolean
  autoProbeEnabled: boolean
  autoProbeIntervalHours: number
  autoProbeFailureThreshold: number
  lastProbeAt: number | null
  lastSyncTickAt: number | null
}

export interface FullPoolProbeRequest {
  scope: SourceScope
  keyword?: string
  autoDisable?: boolean
  failureThreshold?: number
  chunkSize?: number
  statuses?: string[]
  recoveryOnly?: boolean
}

export interface FullPoolProbeStatusDto {
  scopeKey: string
  jobId: string
  running: boolean
  cancelled: boolean
  total: number
  processed: number
  ok: number
  empty: number
  timeout: number
  ssrfBlocked: number
  error: number
  autoDisabledCount: number
  startedAt?: number | null
  finishedAt?: number | null
  errorMessage?: string | null
}

// ---------- Phase 5: Silent Fallback & Offline Export ----------

export type ArchiveFormat = 'EPUB' | 'TXT'

export interface ArchiveBookPayload {
  format: ArchiveFormat
  maxChapters?: number
}

export interface ArchiveBookResponse {
  localBook: LocalBookDto
  archivedChapters: number
  skippedChapters: number
  failedChapters: number
  fallbackChapters: number
  format: ArchiveFormat
}

// ---------- Phase 7: In-Place Offline Book Cache (Pinned L2) ----------

export type BookCacheMode = 'AFTER' | 'ALL_UNCACHED' | 'RETRY_FAILED'

export interface StartBookCachePayload {
  startIndex: number
  mode: BookCacheMode
  count?: number
  chapterIndices?: number[]
}

export interface BookCacheJobStatus {
  jobKey: string
  jobId: string
  running: boolean
  cancelled: boolean
  total: number
  processed: number
  cached: number
  skipped: number
  failed: number
  startedAt: number
  finishedAt: number | null
  errorMessage: string | null
  currentConcurrency?: number
  rateLimited?: boolean
  cooldownRemainingMs?: number
  failedIndices?: number[]
}

export interface BookCacheStatusResponse {
  bookId: number
  cachedCount: number
  pinnedCount: number
  totalCount: number
  job: BookCacheJobStatus | null
}

export interface ClearBookCacheResponse {
  unpinnedCount: number
}
