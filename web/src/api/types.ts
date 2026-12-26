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

  get isUnauthorized(): boolean {
    return this.status === 401
  }
}

export function isOptionalEndpointError(err: unknown): boolean {
  return err instanceof ApiError && err.isOptionalUnavailable
}
