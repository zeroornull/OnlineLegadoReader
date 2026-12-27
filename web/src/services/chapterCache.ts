import { splitParagraphs } from '../utils/format.ts'

export interface ChapterFallbackMeta {
  fallbackUsed?: boolean
  fallbackSourceName?: string | null
  fallbackReason?: string | null
  originalSourceName?: string | null
}

export interface CachedChapterEntry extends ChapterFallbackMeta {
  cacheKey: string
  bookKey: string
  chapterIdx: number
  title: string
  paragraphs: string[]
  updatedAt: number
  byteEstimate: number
}

export interface CacheStats {
  entryCount: number
  estimatedBytes: number
  backend: 'indexeddb' | 'memory'
}

export const DEFAULT_MAX_CACHE_ENTRIES = 180
const DB_NAME = 'online_reader_chapter_cache'
const DB_VERSION = 2
const STORE_NAME = 'chapters'

export function buildScopedBookKey(userId: number | string, bookKey: string): string {
  const normalizedUserId = String(userId).trim() || 'anonymous'
  return `u:${normalizedUserId}::${bookKey}`
}

export function buildChapterCacheKey(
  userId: number | string,
  bookKey: string,
  chapterIdx: number,
): string {
  return `${buildScopedBookKey(userId, bookKey)}::${chapterIdx}`
}

export function isCacheKeyForScopedBook(cacheKey: string, scopedBookKey: string): boolean {
  return cacheKey.startsWith(`${scopedBookKey}::`)
}

export function estimateChapterBytes(title: string, paragraphs: string[]): number {
  let chars = title.length
  for (let i = 0; i < paragraphs.length; i += 1) {
    chars += paragraphs[i].length
  }
  return chars * 2
}

/**
 * Pure LRU pruning planner: returns cacheKeys that should be evicted so entry count stays <= maxEntries.
 */
export function selectEvictionKeys(
  entries: ReadonlyArray<Pick<CachedChapterEntry, 'cacheKey' | 'updatedAt'>>,
  maxEntries: number,
): string[] {
  const cap = Math.max(0, maxEntries)
  if (entries.length <= cap) return []
  const sorted = [...entries].sort((a, b) => a.updatedAt - b.updatedAt)
  const excess = sorted.length - cap
  return sorted.slice(0, excess).map((e) => e.cacheKey)
}

function hasIndexedDb(): boolean {
  return typeof indexedDB !== 'undefined' && indexedDB !== null
}

function idbRequest<T>(req: IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => {
    req.onsuccess = () => resolve(req.result)
    req.onerror = () => reject(req.error ?? new Error('IndexedDB request failed'))
  })
}

function idbTransactionDone(tx: IDBTransaction): Promise<void> {
  return new Promise((resolve, reject) => {
    tx.oncomplete = () => resolve()
    tx.onerror = () => reject(tx.error ?? new Error('IndexedDB transaction failed'))
    tx.onabort = () => reject(tx.error ?? new Error('IndexedDB transaction aborted'))
  })
}

class ChapterCacheService {
  private readonly maxEntries: number
  private dbPromise: Promise<IDBDatabase> | null = null
  private useMemoryFallback = !hasIndexedDb()
  private readonly memoryStore = new Map<string, CachedChapterEntry>()
  private readonly inFlightPrefetch = new Set<string>()
  private readonly bookGenerations = new Map<string, number>()
  private generation = 0

  constructor(maxEntries = DEFAULT_MAX_CACHE_ENTRIES) {
    this.maxEntries = maxEntries
  }

  private async openDb(): Promise<IDBDatabase> {
    if (this.useMemoryFallback) {
      throw new Error('IndexedDB unavailable')
    }
    if (!this.dbPromise) {
      this.dbPromise = new Promise<IDBDatabase>((resolve, reject) => {
        const req = indexedDB.open(DB_NAME, DB_VERSION)
        req.onupgradeneeded = (ev) => {
          const db = req.result
          if (!db.objectStoreNames.contains(STORE_NAME)) {
            const store = db.createObjectStore(STORE_NAME, { keyPath: 'cacheKey' })
            store.createIndex('bookKey', 'bookKey', { unique: false })
            store.createIndex('updatedAt', 'updatedAt', { unique: false })
          } else if (ev.oldVersion < 2) {
            // Clear legacy un-namespaced entries created prior to userId key isolation
            req.transaction?.objectStore(STORE_NAME).clear()
          }
        }
        req.onsuccess = () => resolve(req.result)
        req.onerror = () => {
          this.dbPromise = null
          this.useMemoryFallback = true
          reject(req.error ?? new Error('Failed to open IndexedDB'))
        }
      })
    }
    return this.dbPromise
  }

  async get(
    userId: number | string,
    bookKey: string,
    chapterIdx: number,
  ): Promise<CachedChapterEntry | null> {
    const cacheKey = buildChapterCacheKey(userId, bookKey, chapterIdx)
    if (this.useMemoryFallback) {
      const hit = this.memoryStore.get(cacheKey)
      if (!hit) return null
      hit.updatedAt = Date.now()
      return hit
    }

    try {
      const db = await this.openDb()
      const tx = db.transaction(STORE_NAME, 'readwrite')
      const store = tx.objectStore(STORE_NAME)
      const entry = (await idbRequest(store.get(cacheKey))) as CachedChapterEntry | undefined
      if (!entry) {
        await idbTransactionDone(tx)
        return null
      }
      // Touch LRU timestamp on read
      entry.updatedAt = Date.now()
      store.put(entry)
      await idbTransactionDone(tx)
      return entry
    } catch {
      this.useMemoryFallback = true
      const hit = this.memoryStore.get(cacheKey) ?? null
      if (hit) hit.updatedAt = Date.now()
      return hit
    }
  }

  async put(
    userId: number | string,
    bookKey: string,
    chapterIdx: number,
    title: string,
    contentOrParagraphs: string | string[],
    fallbackMeta?: ChapterFallbackMeta,
  ): Promise<CachedChapterEntry> {
    const scopedBookKey = buildScopedBookKey(userId, bookKey)
    const paragraphs = Array.isArray(contentOrParagraphs)
      ? contentOrParagraphs
      : splitParagraphs(contentOrParagraphs)
    const entry: CachedChapterEntry = {
      cacheKey: buildChapterCacheKey(userId, bookKey, chapterIdx),
      bookKey: scopedBookKey,
      chapterIdx,
      title,
      paragraphs,
      updatedAt: Date.now(),
      byteEstimate: estimateChapterBytes(title, paragraphs),
      ...(fallbackMeta?.fallbackUsed
        ? {
            fallbackUsed: true,
            fallbackSourceName: fallbackMeta.fallbackSourceName ?? null,
            fallbackReason: fallbackMeta.fallbackReason ?? null,
            originalSourceName: fallbackMeta.originalSourceName ?? null,
          }
        : {}),
    }

    if (this.useMemoryFallback) {
      this.memoryStore.set(entry.cacheKey, entry)
      this.pruneMemory()
      return entry
    }

    try {
      const db = await this.openDb()
      const tx = db.transaction(STORE_NAME, 'readwrite')
      const store = tx.objectStore(STORE_NAME)
      store.put(entry)
      await idbTransactionDone(tx)
      await this.pruneIndexedDb(db)
      return entry
    } catch {
      this.useMemoryFallback = true
      this.memoryStore.set(entry.cacheKey, entry)
      this.pruneMemory()
      return entry
    }
  }

  async has(userId: number | string, bookKey: string, chapterIdx: number): Promise<boolean> {
    const cacheKey = buildChapterCacheKey(userId, bookKey, chapterIdx)
    if (this.useMemoryFallback) return this.memoryStore.has(cacheKey)
    try {
      const db = await this.openDb()
      const tx = db.transaction(STORE_NAME, 'readonly')
      const key = await idbRequest(tx.objectStore(STORE_NAME).getKey(cacheKey))
      await idbTransactionDone(tx)
      return key !== undefined
    } catch {
      return this.memoryStore.has(cacheKey)
    }
  }

  async deleteBook(userId: number | string, bookKey: string): Promise<void> {
    const scopedBookKey = buildScopedBookKey(userId, bookKey)
    this.bookGenerations.set(scopedBookKey, (this.bookGenerations.get(scopedBookKey) ?? 0) + 1)
    for (const k of this.inFlightPrefetch) {
      if (isCacheKeyForScopedBook(k, scopedBookKey)) this.inFlightPrefetch.delete(k)
    }
    for (const [k, v] of this.memoryStore) {
      if (v.bookKey === scopedBookKey || isCacheKeyForScopedBook(k, scopedBookKey)) {
        this.memoryStore.delete(k)
      }
    }
    if (this.useMemoryFallback) return
    try {
      const db = await this.openDb()
      const tx = db.transaction(STORE_NAME, 'readwrite')
      const index = tx.objectStore(STORE_NAME).index('bookKey')
      const keys = await idbRequest(index.getAllKeys(IDBKeyRange.only(scopedBookKey)))
      for (const k of keys) {
        tx.objectStore(STORE_NAME).delete(k)
      }
      await idbTransactionDone(tx)
    } catch {
      // best effort cleanup
    }
  }

  async clear(): Promise<void> {
    this.generation += 1
    this.bookGenerations.clear()
    this.memoryStore.clear()
    this.inFlightPrefetch.clear()
    if (this.useMemoryFallback) return
    try {
      const db = await this.openDb()
      const tx = db.transaction(STORE_NAME, 'readwrite')
      tx.objectStore(STORE_NAME).clear()
      await idbTransactionDone(tx)
    } catch {
      // ignore clear failure
    }
  }

  async stats(): Promise<CacheStats> {
    if (this.useMemoryFallback) {
      let bytes = 0
      for (const entry of this.memoryStore.values()) bytes += entry.byteEstimate
      return {
        entryCount: this.memoryStore.size,
        estimatedBytes: bytes,
        backend: 'memory',
      }
    }

    try {
      const db = await this.openDb()
      const tx = db.transaction(STORE_NAME, 'readonly')
      const all = (await idbRequest(tx.objectStore(STORE_NAME).getAll())) as CachedChapterEntry[]
      await idbTransactionDone(tx)
      let bytes = 0
      for (const entry of all) bytes += entry.byteEstimate || 0
      return {
        entryCount: all.length,
        estimatedBytes: bytes,
        backend: 'indexeddb',
      }
    } catch {
      let bytes = 0
      for (const entry of this.memoryStore.values()) bytes += entry.byteEstimate
      return {
        entryCount: this.memoryStore.size,
        estimatedBytes: bytes,
        backend: 'memory',
      }
    }
  }

  /**
   * Non-blocking prefetch for upcoming chapters (default N+1 and N+2).
   * Deduplicates in-flight fetches and silently ignores network errors.
   */
  schedulePrefetch(
    userId: number | string,
    bookKey: string,
    currentIdx: number,
    totalChapters: number,
    fetcher: (idx: number) => Promise<(
      { title: string; content: string; paragraphs?: string[] } & ChapterFallbackMeta
    ) | null>,
    offsets: readonly number[] = [1, 2],
  ): void {
    const gen = this.generation
    const scopedBookKey = buildScopedBookKey(userId, bookKey)
    const bookGen = this.bookGenerations.get(scopedBookKey) ?? 0
    for (const offset of offsets) {
      const targetIdx = currentIdx + offset
      if (targetIdx < 0 || (totalChapters > 0 && targetIdx >= totalChapters)) continue
      const key = buildChapterCacheKey(userId, bookKey, targetIdx)
      if (this.inFlightPrefetch.has(key)) continue
      this.inFlightPrefetch.add(key)

      void (async () => {
        try {
          if (await this.has(userId, bookKey, targetIdx)) return
          if (gen !== this.generation || (this.bookGenerations.get(scopedBookKey) ?? 0) !== bookGen) return
          const fetched = await fetcher(targetIdx)
          if (!fetched || gen !== this.generation || (this.bookGenerations.get(scopedBookKey) ?? 0) !== bookGen) return
          const body = fetched.paragraphs && fetched.paragraphs.length > 0
            ? fetched.paragraphs
            : fetched.content
          await this.put(userId, bookKey, targetIdx, fetched.title, body, {
            fallbackUsed: fetched.fallbackUsed,
            fallbackSourceName: fetched.fallbackSourceName,
            fallbackReason: fetched.fallbackReason,
            originalSourceName: fetched.originalSourceName,
          })
        } catch {
          // Prefetch is best-effort for weak networks
        } finally {
          if (gen === this.generation && (this.bookGenerations.get(scopedBookKey) ?? 0) === bookGen) {
            this.inFlightPrefetch.delete(key)
          }
        }
      })()
    }
  }

  private pruneMemory(): void {
    const keys = selectEvictionKeys(Array.from(this.memoryStore.values()), this.maxEntries)
    for (const k of keys) this.memoryStore.delete(k)
  }

  private async pruneIndexedDb(db: IDBDatabase): Promise<void> {
    const readTx = db.transaction(STORE_NAME, 'readonly')
    const all = (await idbRequest(readTx.objectStore(STORE_NAME).getAll())) as CachedChapterEntry[]
    await idbTransactionDone(readTx)
    const keysToEvict = selectEvictionKeys(all, this.maxEntries)
    if (keysToEvict.length === 0) return

    const writeTx = db.transaction(STORE_NAME, 'readwrite')
    const store = writeTx.objectStore(STORE_NAME)
    for (const k of keysToEvict) store.delete(k)
    await idbTransactionDone(writeTx)
  }
}

export const chapterCache = new ChapterCacheService()
