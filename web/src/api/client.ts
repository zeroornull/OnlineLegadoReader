export interface UserProfile {
  id: number
  username: string
  role: 'ADMIN' | 'USER'
  quotaBytes: number
}

export interface AuthResponse {
  token: string
  user: UserProfile
}

export interface BookSourceDto {
  id: number
  scope: 'PUBLIC' | 'PRIVATE'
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

export interface CreateSourcePayload {
  scope: 'PUBLIC' | 'PRIVATE'
  sourceUrl: string
  name: string
  groupName?: string
  rawJson: string
  enabled?: boolean
}

export interface BookshelfItemDto {
  bookId: number
  name: string
  author: string
  type: 'ONLINE' | 'LOCAL_TXT' | 'LOCAL_EPUB'
  groupName: string
  progressChapterIdx: number
  progressCfi: string | null
  progressPct: number
  progressTextPos: number
  lastReadAt: number
  hasUpdate: boolean
}

export interface LocalBookDto {
  id: number
  type: 'LOCAL_TXT' | 'LOCAL_EPUB'
  name: string
  author: string
  fileSize: number
  updatedAt: number
}

export interface TxtChapterMeta {
  index: number
  title: string
  startLine: number
  endLine: number
}

export interface TxtChapterContent {
  index: number
  title: string
  content: string
}

export interface InviteCodeDto {
  code: string
  maxUses: number
  usedCount: number
  expiresAt: number | null
}

export interface HealthResponse {
  status: string
  version: string
  dbType: string
  timestamp: number
}

const API_BASE = '/api'

function getStoredToken(): string | null {
  return localStorage.getItem('or_token')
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
    let msg = `HTTP ${res.status}`
    try {
      const data = (await res.json()) as { error?: string }
      if (data.error) msg = data.error
    } catch {
      // ignore non-json error body
    }
    throw new Error(msg)
  }
  if (res.status === 204) {
    return undefined as T
  }
  return (await res.json()) as T
}

export const api = {
  health: () => request<HealthResponse>('/health'),

  register: (username: string, password: string, inviteCode?: string) =>
    request<AuthResponse>('/auth/register', {
      method: 'POST',
      body: JSON.stringify({ username, password, inviteCode: inviteCode || null }),
    }),

  login: (username: string, password: string) =>
    request<AuthResponse>('/auth/login', {
      method: 'POST',
      body: JSON.stringify({ username, password }),
    }),

  me: () => request<UserProfile>('/auth/me'),

  listSources: () => request<BookSourceDto[]>('/sources'),

  createSource: (payload: CreateSourcePayload) =>
    request<BookSourceDto>('/sources', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  deleteSource: (id: number) =>
    request<void>(`/sources/${id}`, { method: 'DELETE' }),

  openSearchStream: (query: string): EventSource => {
    const token = getStoredToken() ?? ''
    const params = new URLSearchParams({ q: query, token })
    return new EventSource(`${API_BASE}/search/stream?${params.toString()}`)
  },

  listBookshelf: () => request<BookshelfItemDto[]>('/bookshelf'),

  updateProgress: (payload: {
    bookId: number
    chapterIdx?: number
    cfi?: string | null
    pct?: number
    textPos?: number
  }) =>
    request<void>('/bookshelf/progress', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  listLocalBooks: () => request<LocalBookDto[]>('/local-books'),

  uploadLocalBook: (file: File, title?: string) => {
    const form = new FormData()
    form.append('file', file)
    if (title?.trim()) form.append('title', title.trim())
    return request<LocalBookDto>('/local-books/upload', {
      method: 'POST',
      body: form,
    })
  },

  fetchLocalBookBlob: async (bookId: number): Promise<Blob> => {
    const token = getStoredToken()
    const res = await fetch(`${API_BASE}/local-books/${bookId}/file`, {
      headers: token ? { Authorization: `Bearer ${token}` } : {},
    })
    if (!res.ok) throw new Error(`Failed to fetch book file (HTTP ${res.status})`)
    return await res.blob()
  },

  listTxtChapters: (bookId: number) =>
    request<TxtChapterMeta[]>(`/local-books/${bookId}/chapters`),

  getTxtChapter: (bookId: number, idx: number) =>
    request<TxtChapterContent>(`/local-books/${bookId}/chapters/${idx}`),

  listInvites: () => request<InviteCodeDto[]>('/admin/invites'),

  createInvite: (maxUses = 1, ttlHours = 72) =>
    request<InviteCodeDto>('/admin/invites', {
      method: 'POST',
      body: JSON.stringify({ maxUses, ttlHours }),
    }),
}
