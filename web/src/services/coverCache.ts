/**
 * Module-level in-memory cache for authenticated local book cover blob object URLs.
 * Strictly namespaced by `${userId}::${bookId}` and cleared on logout/account switch.
 */
export class CoverBlobCache {
  private readonly urlCache = new Map<string, string | null>()
  private readonly inFlight = new Map<string, Promise<string | null>>()
  private generation = 0

  static buildKey(userId: number | string, bookId: number): string {
    const normalizedUser = String(userId).trim() || 'anonymous'
    return `${normalizedUser}::${bookId}`
  }

  peek(userId: number | string, bookId: number): string | null | undefined {
    return this.urlCache.get(CoverBlobCache.buildKey(userId, bookId))
  }

  size(): number {
    return this.urlCache.size
  }

  inFlightCount(): number {
    return this.inFlight.size
  }

  async getOrFetch(
    userId: number | string,
    bookId: number,
    fetcher: () => Promise<Blob | null>,
    createUrl: (blob: Blob) => string = (blob) => URL.createObjectURL(blob),
    revokeUrl: (url: string) => void = (url) => URL.revokeObjectURL(url),
  ): Promise<string | null> {
    const key = CoverBlobCache.buildKey(userId, bookId)
    if (this.urlCache.has(key)) {
      return this.urlCache.get(key) ?? null
    }
    const existing = this.inFlight.get(key)
    if (existing) {
      return await existing
    }

    const gen = this.generation
    const promise = (async (): Promise<string | null> => {
      try {
        const blob = await fetcher()
        if (!blob || blob.size === 0) {
          if (gen === this.generation) {
            this.urlCache.set(key, null)
          }
          return null
        }
        const objectUrl = createUrl(blob)
        if (gen !== this.generation) {
          revokeUrl(objectUrl)
          return null
        }
        this.urlCache.set(key, objectUrl)
        return objectUrl
      } catch {
        // Optional endpoint failure should not lock the book out forever on transient errors
        return null
      } finally {
        if (gen === this.generation) {
          this.inFlight.delete(key)
        }
      }
    })()

    this.inFlight.set(key, promise)
    return await promise
  }

  invalidateBook(
    userId: number | string,
    bookId: number,
    revokeUrl: (url: string) => void = (url) => URL.revokeObjectURL(url),
  ): void {
    const key = CoverBlobCache.buildKey(userId, bookId)
    const cached = this.urlCache.get(key)
    if (cached) {
      revokeUrl(cached)
    }
    this.urlCache.delete(key)
    this.inFlight.delete(key)
  }

  clear(revokeUrl: (url: string) => void = (url) => URL.revokeObjectURL(url)): void {
    this.generation += 1
    for (const url of this.urlCache.values()) {
      if (url) {
        try {
          revokeUrl(url)
        } catch {
          // ignore revoke errors
        }
      }
    }
    this.urlCache.clear()
    this.inFlight.clear()
  }
}

export const coverCache = new CoverBlobCache()
