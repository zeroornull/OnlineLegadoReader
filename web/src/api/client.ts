import { consumeSseStream } from './sse'
import {
  ApiError,
  type AddBookshelfPayload,
  type AdminDiagnosticsResponse,
  type ApiKeyDto,
  type ArchiveBookPayload,
  type ArchiveBookResponse,
  type AuthResponse,
  type BookCacheJobStatus,
  type BookCacheStatusResponse,
  type BookDetailDto,
  type BookmarkDto,
  type BookshelfItemDto,
  type BookSourceDetailDto,
  type BookSourceDto,
  type BookType,
  type ChangePasswordPayload,
  type ChapterContentDto,
  type ChapterMetaDto,
  type CheckUpdatesResult,
  type ClearBookCacheResponse,
  type CreateApiKeyPayload,
  type CreateApiKeyResponse,
  type CreateBookmarkPayload,
  type CreateHighlightPayload,
  type CreateSourcePayload,
  type CreateSubscriptionPayload,
  type ExploreCategoriesResponse,
  type FullPoolProbeRequest,
  type FullPoolProbeStatusDto,
  type HealthResponse,
  type HighlightDto,
  type ImportSourcesResult,
  type InviteCodeDto,
  type LocalBookDto,
  type ReadingStatsHeartbeatPayload,
  type ReadingStatsSummaryDto,
  type SearchDoneEvent,
  type SearchResultItem,
  type SearchStatusEvent,
  type SourceAutomationStatusDto,
  type SourceDebugRequest,
  type SourceDebugResponse,
  type SourceProbeItemDto,
  type SourceProbeRequest,
  type SourceProbeResponse,
  type SourceProbeSingleRequest,
  type SourceProbeSummaryDto,
  type SourceScope,
  type SourceSubscriptionDto,
  type StartBookCachePayload,
  type StreamSearchOptions,
  type SubscriptionSyncResult,
  type SwitchCandidateDto,
  type SwitchSourcePayload,
  type TxtChapterContent,
  type TxtChapterMeta,
  type UpdateHighlightPayload,
  type UpdateProgressPayload,
  type UpdateSourcePayload,
  type UpdateSubscriptionPayload,
  type UpdateUserSourceStatePayload,
  type UserProfile,
  type UserSourceStateDto,
} from './types'
import {
  buildLocalBookDownloadName,
  clampExportChapters,
  parseSourceImportJson,
} from '../utils/format'

export * from './types'

const API_BASE = '/api'
const TOKEN_STORAGE_KEY = 'or_token'

export function getStoredToken(): string | null {
  try {
    return localStorage.getItem(TOKEN_STORAGE_KEY)
  } catch {
    return null
  }
}

export function buildAuthHeaders(extra?: Record<string, string>): Record<string, string> {
  const headers: Record<string, string> = { ...(extra ?? {}) }
  const token = getStoredToken()
  if (token && !headers.Authorization) {
    headers.Authorization = `Bearer ${token}`
  }
  return headers
}

async function parseErrorResponse(res: Response): Promise<ApiError> {
  let message = `HTTP ${res.status}`
  let detail: string | undefined
  try {
    const data = (await res.json()) as { error?: string; detail?: string; message?: string }
    if (data.error) message = data.error
    else if (data.message) message = data.message
    if (data.detail) detail = data.detail
  } catch {
    // non-json response body
  }
  return new ApiError({ status: res.status, message, detail })
}

async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers)
  const token = getStoredToken()
  if (token && !headers.has('Authorization')) {
    headers.set('Authorization', `Bearer ${token}`)
  }
  if (init.body && !(init.body instanceof FormData) && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json')
  }

  const res = await fetch(`${API_BASE}${path}`, { ...init, headers })
  if (!res.ok) {
    throw await parseErrorResponse(res)
  }
  if (res.status === 204) {
    return undefined as T
  }
  const text = await res.text()
  if (!text) return undefined as T
  return JSON.parse(text) as T
}

export interface UploadHandle {
  promise: Promise<LocalBookDto>
  abort: () => void
}

function normalizeSearchResult(raw: unknown, fallbackIndex: number): SearchResultItem | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const obj = raw as Record<string, unknown>
  const name = String(obj.name ?? obj.bookName ?? '').trim()
  if (!name) return null
  const author = String(obj.author ?? '').trim()
  const sourceName = String(obj.sourceName ?? obj.originName ?? '未知书源').trim()
  const sourceId = typeof obj.sourceId === 'number' ? obj.sourceId : null
  const bookUrl = typeof obj.bookUrl === 'string' ? obj.bookUrl : null
  const bookId = typeof obj.bookId === 'number' ? obj.bookId : undefined
  const sourceScope =
    obj.sourceScope === 'PUBLIC' || obj.sourceScope === 'PRIVATE' ? obj.sourceScope : undefined

  return {
    key: `${bookId ?? ''}:${sourceId ?? sourceName}:${bookUrl ?? `${name}-${author}-${fallbackIndex}`}`,
    bookId,
    sourceId,
    sourceName,
    sourceScope,
    bookUrl,
    name,
    author,
    coverUrl: typeof obj.coverUrl === 'string' ? obj.coverUrl : null,
    intro: typeof obj.intro === 'string' ? obj.intro : null,
    latestChapter:
      typeof obj.latestChapter === 'string'
        ? obj.latestChapter
        : typeof obj.lastChapter === 'string'
          ? obj.lastChapter
          : null,
    kind: typeof obj.kind === 'string' ? obj.kind : null,
    latencyMs: typeof obj.latencyMs === 'number' ? obj.latencyMs : null,
    healthScore: typeof obj.healthScore === 'number' ? obj.healthScore : null,
  }
}

function normalizeSwitchCandidate(raw: unknown): SwitchCandidateDto | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const obj = raw as Record<string, unknown>
  const sourceId = typeof obj.sourceId === 'number' ? obj.sourceId : null
  const bookUrl = typeof obj.bookUrl === 'string' ? obj.bookUrl.trim() : ''
  if (sourceId === null || !bookUrl) return null
  return {
    sourceId,
    sourceName: String(obj.sourceName ?? obj.originName ?? `书源 #${sourceId}`).trim(),
    sourceScope:
      obj.sourceScope === 'PUBLIC' || obj.sourceScope === 'PRIVATE' ? obj.sourceScope : undefined,
    bookUrl,
    name: String(obj.name ?? obj.bookName ?? '').trim(),
    author: typeof obj.author === 'string' ? obj.author : undefined,
    latestChapter:
      typeof obj.latestChapter === 'string'
        ? obj.latestChapter
        : typeof obj.lastChapter === 'string'
          ? obj.lastChapter
          : null,
    coverUrl: typeof obj.coverUrl === 'string' ? obj.coverUrl : null,
    healthScore: typeof obj.healthScore === 'number' ? obj.healthScore : null,
    latencyMs:
      typeof obj.latencyMs === 'number'
        ? obj.latencyMs
        : typeof obj.avgLatencyMs === 'number'
          ? obj.avgLatencyMs
          : null,
    matchRank: typeof obj.matchRank === 'number' ? obj.matchRank : null,
    chapterCount: typeof obj.chapterCount === 'number' ? obj.chapterCount : null,
    matchScore: typeof obj.matchScore === 'number' ? obj.matchScore : null,
  }
}

export interface StreamSearchHandlers {
  onStatus?: (status: SearchStatusEvent) => void
  onResult?: (item: SearchResultItem) => void
  onDone?: (summary: SearchDoneEvent) => void
  onError?: (message: string) => void
  onRawEvent?: (eventName: string, data: string) => void
}

export const api = {
  // ---------- System ----------
  health: () => request<HealthResponse>('/health'),

  // ---------- Auth ----------
  register: (username: string, password: string, inviteCode?: string) =>
    request<AuthResponse>('/auth/register', {
      method: 'POST',
      body: JSON.stringify({ username, password, inviteCode: inviteCode?.trim() || null }),
    }),

  login: (username: string, password: string) =>
    request<AuthResponse>('/auth/login', {
      method: 'POST',
      body: JSON.stringify({ username, password }),
    }),

  me: () => request<UserProfile>('/auth/me'),

  changePassword: (payload: ChangePasswordPayload) =>
    request<AuthResponse>('/auth/password', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  // ---------- Admin Invites ----------
  listInvites: () => request<InviteCodeDto[]>('/admin/invites'),

  createInvite: (maxUses = 1, ttlHours = 72) =>
    request<InviteCodeDto>('/admin/invites', {
      method: 'POST',
      body: JSON.stringify({ maxUses, ttlHours }),
    }),

  /** Optional contract: DELETE /api/admin/invites/{code} */
  deleteInvite: (code: string) =>
    request<void>(`/admin/invites/${encodeURIComponent(code)}`, { method: 'DELETE' }),

  // ---------- Book Sources ----------
  listSources: () => request<BookSourceDto[]>('/sources'),

  /** Optional contract: GET /api/sources/{id} (returns rawJson for editing/export). */
  getSource: (id: number) => request<BookSourceDetailDto>(`/sources/${id}`),

  createSource: (payload: CreateSourcePayload) =>
    request<BookSourceDto>('/sources', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  /** Optional contract: PATCH /api/sources/{id} (enable/disable or edit fields). */
  updateSource: (id: number, payload: UpdateSourcePayload) =>
    request<BookSourceDto>(`/sources/${id}`, {
      method: 'PATCH',
      body: JSON.stringify(payload),
    }),

  deleteSource: (id: number) =>
    request<void>(`/sources/${id}`, { method: 'DELETE' }),

  /**
   * Batch imports Legado 3.0 JSON (single object or array).
   * Uses optional POST /api/sources/import when available and falls back to per-item POST /api/sources.
   */
  importSourcesJson: async (scope: SourceScope, rawJson: string): Promise<ImportSourcesResult> => {
    const entries = parseSourceImportJson(rawJson)
    try {
      return await request<ImportSourcesResult>('/sources/import', {
        method: 'POST',
        body: JSON.stringify({ scope, rawJson }),
      })
    } catch (err) {
      if (!(err instanceof ApiError && err.isOptionalUnavailable)) {
        throw err
      }
    }

    const created: BookSourceDto[] = []
    let failed = 0
    for (const entry of entries) {
      try {
        const dto = await request<BookSourceDto>('/sources', {
          method: 'POST',
          body: JSON.stringify({
            scope,
            name: entry.name,
            sourceUrl: entry.sourceUrl,
            groupName: entry.groupName,
            rawJson: entry.rawJson,
            enabled: entry.enabled,
          } satisfies CreateSourcePayload),
        })
        created.push(dto)
      } catch {
        failed += 1
      }
    }
    return {
      imported: created.length,
      skipped: 0,
      failed,
      sources: created,
    }
  },

  // ---------- SSE Streaming Search ----------
  /** Preferred SSE search client using fetch ReadableStream + Authorization header + AbortSignal. */
  streamSearch: async (
    query: string,
    handlers: StreamSearchHandlers,
    options?: StreamSearchOptions,
  ): Promise<void> => {
    const params = new URLSearchParams({ q: query })
    if (typeof options?.offset === 'number' && Number.isFinite(options.offset) && options.offset >= 0) {
      params.set('offset', String(Math.trunc(options.offset)))
    }
    if (typeof options?.limit === 'number' && Number.isFinite(options.limit) && options.limit > 0) {
      params.set('limit', String(Math.trunc(options.limit)))
    }
    if (typeof options?.budgetMs === 'number' && Number.isFinite(options.budgetMs) && options.budgetMs > 0) {
      params.set('budgetMs', String(Math.trunc(options.budgetMs)))
    }
    let seenIdx = 0
    const res = await consumeSseStream(`${API_BASE}/search/stream?${params.toString()}`, {
      headers: buildAuthHeaders(),
      signal: options?.signal,
      onEvent: (evt) => {
        handlers.onRawEvent?.(evt.event, evt.data)
        if (evt.event === 'status') {
          try {
            handlers.onStatus?.(JSON.parse(evt.data) as SearchStatusEvent)
          } catch {
            handlers.onStatus?.({ message: evt.data })
          }
          return
        }
        if (evt.event === 'result') {
          try {
            const payload = JSON.parse(evt.data) as unknown
            const items = Array.isArray(payload)
              ? payload
              : payload && typeof payload === 'object' && Array.isArray((payload as { books?: unknown[] }).books)
                ? (payload as { books: unknown[] }).books
                : [payload]
            for (const raw of items) {
              const normalized = normalizeSearchResult(raw, seenIdx++)
              if (normalized) handlers.onResult?.(normalized)
            }
          } catch {
            handlers.onError?.('搜索结果 JSON 解析失败')
          }
          return
        }
        if (evt.event === 'done') {
          try {
            handlers.onDone?.(JSON.parse(evt.data) as SearchDoneEvent)
          } catch {
            handlers.onDone?.({})
          }
          return
        }
        if (evt.event === 'error') {
          try {
            const errObj = JSON.parse(evt.data) as { error?: string; message?: string }
            handlers.onError?.(errObj.error ?? errObj.message ?? evt.data)
          } catch {
            handlers.onError?.(evt.data || '搜索流异常')
          }
        }
      },
    })

    if (!res.ok) {
      throw await parseErrorResponse(res)
    }
  },

  // ---------- Unified Online Book Contracts (optional until app-api wiring) ----------
  /** Optional contract: GET /api/books/{id} */
  getBookDetail: (bookId: number) => request<BookDetailDto>(`/books/${bookId}`),

  /** Optional contract: GET /api/books/{id}/chapters */
  listBookChapters: (bookId: number) => request<ChapterMetaDto[]>(`/books/${bookId}/chapters`),

  /** Optional contract: GET /api/books/{id}/chapters/{idx} */
  getBookChapter: (bookId: number, idx: number, options?: { fallback?: boolean }) => {
    const query = options?.fallback === false ? '?fallback=false' : ''
    return request<ChapterContentDto>(`/books/${bookId}/chapters/${idx}${query}`)
  },

  /** Optional contract: POST /api/books/{id}/archive (export online book to local EPUB/TXT copy). */
  archiveBook: (bookId: number, payload: ArchiveBookPayload) => {
    const body: ArchiveBookPayload = { format: payload.format }
    if (typeof payload.maxChapters === 'number' && Number.isFinite(payload.maxChapters)) {
      body.maxChapters = clampExportChapters(payload.maxChapters)
    }
    return request<ArchiveBookResponse>(`/books/${bookId}/archive`, {
      method: 'POST',
      body: JSON.stringify(body),
    })
  },

  // ---------- In-Place Offline Book Cache ----------
  /** Starts an in-place server cache job for an online book (pins chapters in L2 disk cache). */
  startBookCache: (bookId: number, payload: StartBookCachePayload) => {
    const startIndex = Number.isFinite(payload.startIndex) ? Math.max(0, Math.trunc(payload.startIndex)) : 0
    const body: StartBookCachePayload = {
      startIndex,
      mode: payload.mode,
    }
    if (
      payload.mode === 'AFTER' &&
      typeof payload.count === 'number' &&
      Number.isFinite(payload.count)
    ) {
      body.count = Math.max(1, Math.trunc(payload.count))
    }
    if (Array.isArray(payload.chapterIndices) && payload.chapterIndices.length > 0) {
      const seen = new Set<number>()
      const indices: number[] = []
      for (const rawIdx of payload.chapterIndices) {
        if (typeof rawIdx === 'number' && Number.isFinite(rawIdx) && rawIdx >= 0) {
          const idx = Math.trunc(rawIdx)
          if (!seen.has(idx)) {
            seen.add(idx)
            indices.push(idx)
          }
        }
      }
      if (indices.length > 0) {
        body.chapterIndices = indices
      }
    }
    return request<BookCacheJobStatus>(`/books/${bookId}/cache`, {
      method: 'POST',
      body: JSON.stringify(body),
    })
  },

  /** Fetches cached/pinned chapter counts and the latest cache job status for an online book. */
  getBookCacheStatus: (bookId: number) =>
    request<BookCacheStatusResponse>(`/books/${bookId}/cache/status`),

  /** Requests cancellation of the active offline cache job for an online book. */
  cancelBookCache: async (bookId: number): Promise<BookCacheJobStatus | null> => {
    const res = await request<BookCacheJobStatus | null | undefined>(
      `/books/${bookId}/cache/cancel`,
      { method: 'POST' },
    )
    return res ?? null
  },

  /** Unpins all pinned offline cache entries for an online book. */
  clearBookCache: (bookId: number) =>
    request<ClearBookCacheResponse>(`/books/${bookId}/cache`, { method: 'DELETE' }),

  // ---------- Bookshelf ----------
  listBookshelf: () => request<BookshelfItemDto[]>('/bookshelf'),

  /** Optional contract: POST /api/bookshelf */
  addToBookshelf: (payload: AddBookshelfPayload) =>
    request<BookshelfItemDto>('/bookshelf', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  /** Optional contract: DELETE /api/bookshelf/{bookId} */
  removeFromBookshelf: (bookId: number) =>
    request<void>(`/bookshelf/${bookId}`, { method: 'DELETE' }),

  updateProgress: (payload: UpdateProgressPayload) =>
    request<void>('/bookshelf/progress', {
      method: 'POST',
      body: JSON.stringify({
        bookId: payload.bookId,
        chapterIdx: payload.chapterIdx ?? 0,
        cfi: payload.cfi ?? null,
        pct: payload.pct ?? 0,
        textPos: payload.textPos ?? 0,
      }),
    }),

  /** Flushes progress with keepalive during pagehide/beforeunload when possible. */
  updateProgressKeepalive: (payload: UpdateProgressPayload): void => {
    const token = getStoredToken()
    if (!token) return
    void fetch(`${API_BASE}/bookshelf/progress`, {
      method: 'POST',
      keepalive: true,
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({
        bookId: payload.bookId,
        chapterIdx: payload.chapterIdx ?? 0,
        cfi: payload.cfi ?? null,
        pct: payload.pct ?? 0,
        textPos: payload.textPos ?? 0,
      }),
    }).catch(() => {
      // best effort on unload
    })
  },

  // ---------- Local Books ----------
  listLocalBooks: () => request<LocalBookDto[]>('/local-books'),

  /** Optional contract: DELETE /api/local-books/{id} */
  deleteLocalBook: (bookId: number) =>
    request<void>(`/local-books/${bookId}`, { method: 'DELETE' }),

  uploadLocalBook: (file: File, title?: string) => {
    const form = new FormData()
    form.append('file', file)
    if (title?.trim()) form.append('title', title.trim())
    return request<LocalBookDto>('/local-books/upload', {
      method: 'POST',
      body: form,
    })
  },

  /** Upload with live percentage progress via XMLHttpRequest. */
  uploadLocalBookWithProgress: (
    file: File,
    title?: string,
    onProgress?: (percent: number, loaded: number, total: number) => void,
  ): UploadHandle => {
    const xhr = new XMLHttpRequest()
    const promise = new Promise<LocalBookDto>((resolve, reject) => {
      xhr.open('POST', `${API_BASE}/local-books/upload`, true)
      const token = getStoredToken()
      if (token) xhr.setRequestHeader('Authorization', `Bearer ${token}`)

      xhr.upload.onprogress = (ev) => {
        if (ev.lengthComputable && ev.total > 0) {
          onProgress?.(Math.min(100, (ev.loaded / ev.total) * 100), ev.loaded, ev.total)
        }
      }

      xhr.onload = () => {
        if (xhr.status >= 200 && xhr.status < 300) {
          try {
            resolve(JSON.parse(xhr.responseText) as LocalBookDto)
          } catch {
            reject(new ApiError({ status: xhr.status, message: '上传响应解析失败' }))
          }
          return
        }
        let msg = `HTTP ${xhr.status}`
        try {
          const parsed = JSON.parse(xhr.responseText) as { error?: string; message?: string }
          if (parsed.error) msg = parsed.error
          else if (parsed.message) msg = parsed.message
        } catch {
          // ignore
        }
        reject(new ApiError({ status: xhr.status, message: msg }))
      }

      xhr.onerror = () => reject(new ApiError({ status: 0, message: '网络异常，上传中断' }))
      xhr.onabort = () => reject(new ApiError({ status: 0, message: '已取消上传' }))

      const form = new FormData()
      form.append('file', file)
      if (title?.trim()) form.append('title', title.trim())
      xhr.send(form)
    })

    return {
      promise,
      abort: () => xhr.abort(),
    }
  },

  localBookFileUrl: (bookId: number): string => `${API_BASE}/local-books/${bookId}/file`,

  localBookCoverUrl: (bookId: number): string => `${API_BASE}/local-books/${bookId}/cover`,

  fetchLocalBookBlob: async (bookId: number, signal?: AbortSignal): Promise<Blob> => {
    const res = await fetch(`${API_BASE}/local-books/${bookId}/file`, {
      headers: buildAuthHeaders(),
      signal,
    })
    if (!res.ok) throw await parseErrorResponse(res)
    return await res.blob()
  },

  /** Fetches a local book file with Bearer auth and triggers a safe Blob download. */
  downloadLocalBookBlob: async (
    bookId: number,
    options?: { title?: string; type?: BookType; signal?: AbortSignal },
  ): Promise<string> => {
    const res = await fetch(`${API_BASE}/local-books/${bookId}/file`, {
      headers: buildAuthHeaders(),
      signal: options?.signal,
    })
    if (!res.ok) throw await parseErrorResponse(res)
    const blob = await res.blob()
    const contentType = res.headers.get('Content-Type')?.toLowerCase() ?? ''
    const contentDisposition = res.headers.get('Content-Disposition')?.toLowerCase() ?? ''
    const inferredType: 'LOCAL_EPUB' | 'LOCAL_TXT' =
      options?.type === 'LOCAL_EPUB'
        ? 'LOCAL_EPUB'
        : options?.type === 'LOCAL_TXT'
          ? 'LOCAL_TXT'
          : contentType.includes('epub') || contentDisposition.includes('.epub')
            ? 'LOCAL_EPUB'
            : 'LOCAL_TXT'
    const filename = buildLocalBookDownloadName(options?.title || `book-${bookId}`, inferredType)
    if (typeof document !== 'undefined' && typeof URL !== 'undefined') {
      const objectUrl = URL.createObjectURL(blob)
      const link = document.createElement('a')
      link.href = objectUrl
      link.download = filename
      link.rel = 'noopener'
      document.body.appendChild(link)
      link.click()
      document.body.removeChild(link)
      setTimeout(() => URL.revokeObjectURL(objectUrl), 1000)
    }
    return filename
  },

  /** Optional contract: GET /api/local-books/{id}/cover */
  fetchLocalBookCoverBlob: async (bookId: number): Promise<Blob | null> => {
    const res = await fetch(`${API_BASE}/local-books/${bookId}/cover`, {
      headers: buildAuthHeaders(),
    })
    if (res.status === 404 || res.status === 405 || res.status === 501) return null
    if (!res.ok) return null
    const blob = await res.blob()
    return blob.size > 0 ? blob : null
  },

  listTxtChapters: (bookId: number) =>
    request<TxtChapterMeta[]>(`/local-books/${bookId}/chapters`),

  getTxtChapter: (bookId: number, idx: number) =>
    request<TxtChapterContent>(`/local-books/${bookId}/chapters/${idx}`),

  // ---------- Bookmarks (optional until app-api wiring) ----------
  /** Optional contract: GET /api/books/{id}/bookmarks */
  listBookmarks: (bookId: number) => request<BookmarkDto[]>(`/books/${bookId}/bookmarks`),

  /** Optional contract: POST /api/books/{id}/bookmarks */
  createBookmark: (bookId: number, payload: CreateBookmarkPayload) =>
    request<BookmarkDto>(`/books/${bookId}/bookmarks`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  /** Optional contract: DELETE /api/bookmarks/{id} */
  deleteBookmark: (bookmarkId: number) =>
    request<void>(`/bookmarks/${bookmarkId}`, { method: 'DELETE' }),

  // ---------- Phase 2: Source Debug & Explore ----------
  debugSource: (sourceId: number, payload: SourceDebugRequest) =>
    request<SourceDebugResponse>(`/sources/${sourceId}/debug`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  getExploreCategories: (sourceId: number) =>
    request<ExploreCategoriesResponse>(`/sources/${sourceId}/explore`),

  getExploreBooks: async (
    sourceId: number,
    categoryUrl: string,
    page = 1,
  ): Promise<SearchResultItem[]> => {
    const params = new URLSearchParams({ url: categoryUrl, page: String(page) })
    const raw = await request<unknown>(`/sources/${sourceId}/explore/books?${params.toString()}`)
    const list = Array.isArray(raw)
      ? raw
      : raw && typeof raw === 'object' && Array.isArray((raw as { books?: unknown[] }).books)
        ? (raw as { books: unknown[] }).books
        : []
    const normalized: SearchResultItem[] = []
    list.forEach((item, idx) => {
      const entry = normalizeSearchResult(item, idx)
      if (entry) {
        if (entry.sourceId === null) entry.sourceId = sourceId
        normalized.push(entry)
      }
    })
    return normalized
  },

  // ---------- Phase 2: Source Subscriptions ----------
  listSubscriptions: () => request<SourceSubscriptionDto[]>('/subscriptions'),

  createSubscription: (payload: CreateSubscriptionPayload) =>
    request<SourceSubscriptionDto>('/subscriptions', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  updateSubscription: (id: number, payload: UpdateSubscriptionPayload) =>
    request<SourceSubscriptionDto>(`/subscriptions/${id}`, {
      method: 'PATCH',
      body: JSON.stringify(payload),
    }),

  deleteSubscription: (id: number) =>
    request<void>(`/subscriptions/${id}`, { method: 'DELETE' }),

  syncSubscription: (id: number) =>
    request<SubscriptionSyncResult>(`/subscriptions/${id}/sync`, { method: 'POST' }),

  // ---------- Phase 2: API Keys ----------
  listApiKeys: () => request<ApiKeyDto[]>('/keys'),

  createApiKey: (payload: CreateApiKeyPayload) =>
    request<CreateApiKeyResponse>('/keys', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  revokeApiKey: (id: number) =>
    request<void>(`/keys/${id}`, { method: 'DELETE' }),

  // ---------- Phase 2: Encrypted Per-User Source State ----------
  getSourceState: (sourceId: number) =>
    request<UserSourceStateDto>(`/sources/${sourceId}/state`),

  updateSourceState: (sourceId: number, payload: UpdateUserSourceStatePayload) =>
    request<UserSourceStateDto>(`/sources/${sourceId}/state`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),

  deleteSourceState: (sourceId: number) =>
    request<void>(`/sources/${sourceId}/state`, { method: 'DELETE' }),

  // ---------- Phase 2: Switch Source & Check Updates ----------
  getSwitchCandidates: async (bookId: number, keyword?: string): Promise<SwitchCandidateDto[]> => {
    const raw = await request<unknown>(`/books/${bookId}/switch-candidates`, {
      method: 'POST',
      body: JSON.stringify(keyword ? { keyword } : {}),
    })
    const list = Array.isArray(raw)
      ? raw
      : raw && typeof raw === 'object' && Array.isArray((raw as { candidates?: unknown[] }).candidates)
        ? (raw as { candidates: unknown[] }).candidates
        : []
    return list
      .map((item) => normalizeSwitchCandidate(item))
      .filter((item): item is SwitchCandidateDto => item !== null)
  },

  switchBookSource: (bookId: number, payload: SwitchSourcePayload) =>
    request<BookshelfItemDto>(`/books/${bookId}/switch-source`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  checkBookshelfUpdates: () =>
    request<CheckUpdatesResult>('/bookshelf/check-updates', { method: 'POST' }),

  // ---------- Phase 2: Admin Diagnostics ----------
  getAdminDiagnostics: () =>
    request<AdminDiagnosticsResponse>('/admin/diagnostics'),

  // ---------- Phase 3: Highlights & Notes (optional until app-api wiring) ----------
  listHighlights: (bookId: number) =>
    request<HighlightDto[]>(`/books/${bookId}/highlights`),

  createHighlight: (bookId: number, payload: CreateHighlightPayload) =>
    request<HighlightDto>(`/books/${bookId}/highlights`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  updateHighlight: (highlightId: number, payload: UpdateHighlightPayload) =>
    request<HighlightDto>(`/highlights/${highlightId}`, {
      method: 'PATCH',
      body: JSON.stringify(payload),
    }),

  deleteHighlight: (highlightId: number) =>
    request<void>(`/highlights/${highlightId}`, { method: 'DELETE' }),

  // ---------- Phase 3: Reading Stats (optional until app-api wiring) ----------
  sendReadingHeartbeat: (payload: ReadingStatsHeartbeatPayload) => {
    const safeSeconds = Math.max(0, Math.round(payload.deltaSeconds))
    const safeChapters = Math.max(0, Math.round(payload.deltaChapters ?? 0))
    const safeChars = Math.max(0, Math.round(payload.deltaChars ?? 0))
    return request<void>('/stats/heartbeat', {
      method: 'POST',
      body: JSON.stringify({
        bookId: payload.bookId,
        deltaSeconds: safeSeconds,
        ...(safeChapters > 0 ? { deltaChapters: safeChapters } : {}),
        ...(safeChars > 0 ? { deltaChars: safeChars } : {}),
      }),
    })
  },

  /** Best-effort heartbeat flush using keepalive during pagehide/visibilitychange/unmount. */
  sendReadingHeartbeatKeepalive: (payload: ReadingStatsHeartbeatPayload): void => {
    const token = getStoredToken()
    if (!token) return
    const safeSeconds = Math.max(0, Math.round(payload.deltaSeconds))
    const safeChapters = Math.max(0, Math.round(payload.deltaChapters ?? 0))
    const safeChars = Math.max(0, Math.round(payload.deltaChars ?? 0))
    if (safeSeconds <= 0 && safeChapters <= 0 && safeChars <= 0) return
    void fetch(`${API_BASE}/stats/heartbeat`, {
      method: 'POST',
      keepalive: true,
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({
        bookId: payload.bookId,
        deltaSeconds: safeSeconds,
        ...(safeChapters > 0 ? { deltaChapters: safeChapters } : {}),
        ...(safeChars > 0 ? { deltaChars: safeChars } : {}),
      }),
    }).catch(() => {
      // best effort on unload
    })
  },

  getReadingStats: (days = 30) => {
    const safeDays = Number.isFinite(days) ? Math.min(365, Math.max(1, Math.trunc(days))) : 30
    return request<ReadingStatsSummaryDto>(`/stats/reading?days=${safeDays}`)
  },

  // ---------- Phase 4: Book Source Probe & Automation (optional until app-api wiring) ----------
  probeSources: (payload: SourceProbeRequest) =>
    request<SourceProbeResponse>('/sources/probe', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  probeSource: (id: number, payload: SourceProbeSingleRequest = {}) =>
    request<SourceProbeItemDto>(`/sources/${id}/probe`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  getProbeSummary: (scope: SourceScope) =>
    request<SourceProbeSummaryDto>(`/sources/probe/summary?scope=${encodeURIComponent(scope)}`),

  getProbeStatus: () =>
    request<SourceAutomationStatusDto>('/sources/probe/status'),

  startFullPoolProbe: (payload: FullPoolProbeRequest) =>
    request<FullPoolProbeStatusDto>('/sources/probe/full', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  getFullPoolProbeStatus: async (scope: SourceScope): Promise<FullPoolProbeStatusDto | null> => {
    const res = await request<FullPoolProbeStatusDto | null | undefined>(
      `/sources/probe/full/status?scope=${encodeURIComponent(scope)}`,
    )
    return res ?? null
  },

  cancelFullPoolProbe: (scope: SourceScope) =>
    request<FullPoolProbeStatusDto>('/sources/probe/full/cancel', {
      method: 'POST',
      body: JSON.stringify({ scope }),
    }),
}
