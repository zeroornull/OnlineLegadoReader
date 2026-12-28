import {
  CUSTOM_FONT_FAMILY,
  WENKAI_FONT_FAMILY,
  WENKAI_FONT_URL,
} from '../utils/readerFonts.ts'

export { CUSTOM_FONT_FAMILY, WENKAI_FONT_FAMILY, WENKAI_FONT_URL }

export type CustomFontFormat = 'woff2' | 'woff' | 'otf' | 'ttf'

export interface CustomFontMeta {
  name: string
  format: CustomFontFormat
  size: number
  updatedAt: number
}

export interface StoredCustomFont extends CustomFontMeta {
  id: 'custom'
  data: ArrayBuffer
}

export type CustomFontValidationResult =
  | { ok: true; format: CustomFontFormat; size: number }
  | { ok: false; error: string }

export const CUSTOM_FONT_DB_NAME = 'online_reader_custom_fonts'
export const CUSTOM_FONT_DB_VERSION = 1
export const CUSTOM_FONT_MAX_BYTES = 30 * 1024 * 1024

const STORE_NAME = 'fonts'
const SLOT_KEY = 'custom'

type FontFaceCtor = new (
  family: string,
  source: string | ArrayBuffer | ArrayBufferView,
  descriptors?: FontFaceDescriptors,
) => FontFace

function toBytes(input: ArrayBuffer | Uint8Array): Uint8Array {
  return input instanceof Uint8Array ? input : new Uint8Array(input)
}

/**
 * Detects font format strictly from leading magic bytes.
 * - woff2: 77 4F 46 32 ("wOF2")
 * - woff:  77 4F 46 46 ("wOFF")
 * - otf:   4F 54 54 4F ("OTTO")
 * - ttf:   00 01 00 00 | 74 72 75 65 ("true") | 74 79 70 31 ("typ1")
 */
export function detectFontFormat(input: ArrayBuffer | Uint8Array): CustomFontFormat | null {
  const bytes = toBytes(input)
  if (bytes.byteLength < 4) return null
  const b0 = bytes[0]
  const b1 = bytes[1]
  const b2 = bytes[2]
  const b3 = bytes[3]

  if (b0 === 0x77 && b1 === 0x4f && b2 === 0x46 && b3 === 0x32) return 'woff2'
  if (b0 === 0x77 && b1 === 0x4f && b2 === 0x46 && b3 === 0x46) return 'woff'
  if (b0 === 0x4f && b1 === 0x54 && b2 === 0x54 && b3 === 0x4f) return 'otf'
  if (
    (b0 === 0x00 && b1 === 0x01 && b2 === 0x00 && b3 === 0x00) ||
    (b0 === 0x74 && b1 === 0x72 && b2 === 0x75 && b3 === 0x65) ||
    (b0 === 0x74 && b1 === 0x79 && b2 === 0x70 && b3 === 0x31)
  ) {
    return 'ttf'
  }
  return null
}

/**
 * Validates custom font binary data for non-emptiness, 30 MiB cap, and magic bytes.
 */
export function validateCustomFontBytes(
  input: ArrayBuffer | Uint8Array,
  declaredSize?: number,
): CustomFontValidationResult {
  const bytes = toBytes(input)
  const effectiveSize =
    typeof declaredSize === 'number' && Number.isFinite(declaredSize) && declaredSize >= 0
      ? Math.max(bytes.byteLength, Math.trunc(declaredSize))
      : bytes.byteLength

  if (effectiveSize <= 0 || bytes.byteLength <= 0) {
    return {
      ok: false,
      error: '字体文件为空，请选择有效的 .ttf / .otf / .woff2 / .woff 文件',
    }
  }
  if (effectiveSize > CUSTOM_FONT_MAX_BYTES) {
    return {
      ok: false,
      error: '字体文件超过 30 MB 上限，请改用更小的字体或 woff2 格式',
    }
  }
  const format = detectFontFormat(bytes)
  if (!format) {
    return {
      ok: false,
      error: '无法识别字体文件格式，仅支持有效的 .ttf / .otf / .woff2 / .woff 字体',
    }
  }
  return { ok: true, format, size: effectiveSize }
}

export function formatFontFormatLabel(format: CustomFontFormat): string {
  return format.toUpperCase()
}

export function sanitizeFontFileName(rawName: string): string {
  const cleaned = rawName
    .replace(/[\u0000-\u001f\u007f]/g, '')
    .replace(/[/\\]+/g, ' ')
    .trim()
  return cleaned ? cleaned.slice(0, 120) : '自定义字体'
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

function getFontFaceCtor(doc: Document): FontFaceCtor | null {
  const win = doc.defaultView as (Window & { FontFace?: FontFaceCtor }) | null
  if (win?.FontFace) return win.FontFace
  if (typeof FontFace !== 'undefined') return FontFace as unknown as FontFaceCtor
  return null
}

function resolveWenKaiUrl(doc: Document): string {
  const hostOrigin =
    typeof window !== 'undefined' && window.location?.origin && window.location.origin !== 'null'
      ? window.location.origin
      : ''
  const docOrigin =
    doc.defaultView?.location?.origin && doc.defaultView.location.origin !== 'null'
      ? doc.defaultView.location.origin
      : ''
  const origin = hostOrigin || docOrigin
  if (origin) {
    return new URL(WENKAI_FONT_URL, origin).href
  }
  return WENKAI_FONT_URL
}

const wenkaiPromises = new WeakMap<Document, Promise<void>>()

/**
 * Lazy-loads the bundled LXGW WenKai Regular webfont into the target document's FontFaceSet.
 * Uses an absolute same-origin URL so blob:-backed EPUB iframes resolve against 'self'.
 */
export function ensureWenKaiOnDocument(doc: Document, forceRetry = false): Promise<void> {
  if (!doc || !doc.fonts) return Promise.resolve()
  if (forceRetry) {
    wenkaiPromises.delete(doc)
  }
  const existing = wenkaiPromises.get(doc)
  if (existing) return existing

  const FontFaceCtor = getFontFaceCtor(doc)
  if (!FontFaceCtor) return Promise.resolve()

  const url = resolveWenKaiUrl(doc)
  const task = (async () => {
    const face = new FontFaceCtor(WENKAI_FONT_FAMILY, `url("${url}")`, {
      style: 'normal',
      weight: '400',
      display: 'swap',
    })
    await face.load()
    doc.fonts.add(face)
  })().catch((err) => {
    wenkaiPromises.delete(doc)
    throw err
  })

  wenkaiPromises.set(doc, task)
  return task
}

function toMeta(record: StoredCustomFont): CustomFontMeta {
  return {
    name: record.name,
    format: record.format,
    size: record.size,
    updatedAt: record.updatedAt,
  }
}

class CustomFontStoreService {
  private dbPromise: Promise<IDBDatabase> | null = null
  private useMemoryFallback = !hasIndexedDb()
  private memoryRecord: StoredCustomFont | null = null
  private cachedRecord: StoredCustomFont | null = null
  private loadedFromStorage = false
  private version = 0
  private readonly docFaces = new WeakMap<Document, { version: number; face: FontFace }>()

  private async openDb(): Promise<IDBDatabase> {
    if (this.useMemoryFallback) {
      throw new Error('IndexedDB unavailable')
    }
    if (!this.dbPromise) {
      this.dbPromise = new Promise<IDBDatabase>((resolve, reject) => {
        const req = indexedDB.open(CUSTOM_FONT_DB_NAME, CUSTOM_FONT_DB_VERSION)
        req.onupgradeneeded = () => {
          const db = req.result
          if (!db.objectStoreNames.contains(STORE_NAME)) {
            db.createObjectStore(STORE_NAME, { keyPath: 'id' })
          }
        }
        req.onsuccess = () => resolve(req.result)
        req.onerror = () => {
          this.dbPromise = null
          this.useMemoryFallback = true
          reject(req.error ?? new Error('Failed to open custom font IndexedDB'))
        }
      })
    }
    return this.dbPromise
  }

  getVersion(): number {
    return this.version
  }

  hasCachedFont(): boolean {
    return this.cachedRecord !== null
  }

  async getRecord(): Promise<StoredCustomFont | null> {
    if (this.loadedFromStorage) {
      return this.cachedRecord
    }
    if (this.useMemoryFallback) {
      this.cachedRecord = this.memoryRecord
      this.loadedFromStorage = true
      return this.cachedRecord
    }
    try {
      const db = await this.openDb()
      const tx = db.transaction(STORE_NAME, 'readonly')
      const entry = (await idbRequest(tx.objectStore(STORE_NAME).get(SLOT_KEY))) as
        | StoredCustomFont
        | undefined
      await idbTransactionDone(tx)
      if (entry && entry.data instanceof ArrayBuffer) {
        this.cachedRecord = entry
      } else {
        this.cachedRecord = null
      }
      this.loadedFromStorage = true
      return this.cachedRecord
    } catch {
      this.useMemoryFallback = true
      this.cachedRecord = this.memoryRecord
      this.loadedFromStorage = true
      return this.cachedRecord
    }
  }

  async getMeta(): Promise<CustomFontMeta | null> {
    const rec = await this.getRecord()
    return rec ? toMeta(rec) : null
  }

  async ensureLoaded(doc?: Document): Promise<CustomFontMeta | null> {
    const rec = await this.getRecord()
    const targetDoc = doc ?? (typeof document !== 'undefined' ? document : undefined)
    if (!rec) {
      if (targetDoc) this.removeFromDocument(targetDoc)
      return null
    }
    if (targetDoc) {
      await this.applyToDocument(targetDoc)
    }
    return toMeta(rec)
  }

  async saveFontFile(file: File): Promise<CustomFontMeta> {
    if (file.size <= 0) {
      throw new Error('字体文件为空，请选择有效的 .ttf / .otf / .woff2 / .woff 文件')
    }
    if (file.size > CUSTOM_FONT_MAX_BYTES) {
      throw new Error('字体文件超过 30 MB 上限，请改用更小的字体或 woff2 格式')
    }

    const data = await file.arrayBuffer()
    const validation = validateCustomFontBytes(data, file.size)
    if (!validation.ok) {
      throw new Error(validation.error)
    }

    const record: StoredCustomFont = {
      id: SLOT_KEY,
      name: sanitizeFontFileName(file.name),
      format: validation.format,
      size: validation.size,
      data,
      updatedAt: Date.now(),
    }

    // Parse-check before persisting so corrupted files with valid magic headers fail cleanly.
    let loadedMainFace: FontFace | null = null
    if (typeof document !== 'undefined' && document.fonts) {
      const FontFaceCtor = getFontFaceCtor(document)
      if (FontFaceCtor) {
        try {
          const face = new FontFaceCtor(CUSTOM_FONT_FAMILY, data.slice(0), { display: 'swap' })
          await face.load()
          loadedMainFace = face
        } catch {
          throw new Error('字体文件解析失败，文件可能已损坏或不被当前浏览器支持')
        }
      }
    }

    if (this.useMemoryFallback) {
      this.memoryRecord = record
    } else {
      try {
        const db = await this.openDb()
        const tx = db.transaction(STORE_NAME, 'readwrite')
        tx.objectStore(STORE_NAME).put(record)
        await idbTransactionDone(tx)
      } catch {
        this.useMemoryFallback = true
        this.memoryRecord = record
      }
    }

    this.cachedRecord = record
    this.loadedFromStorage = true
    this.version += 1

    if (typeof document !== 'undefined' && document.fonts && loadedMainFace) {
      this.replaceFaceOnDocument(document, loadedMainFace, this.version)
    }

    return toMeta(record)
  }

  async removeFont(): Promise<void> {
    this.memoryRecord = null
    this.cachedRecord = null
    this.loadedFromStorage = true
    this.version += 1

    if (typeof document !== 'undefined' && document.fonts) {
      this.removeFromDocument(document)
    }

    if (this.useMemoryFallback) return
    try {
      const db = await this.openDb()
      const tx = db.transaction(STORE_NAME, 'readwrite')
      tx.objectStore(STORE_NAME).delete(SLOT_KEY)
      await idbTransactionDone(tx)
    } catch {
      // best effort cleanup
    }
  }

  async applyToDocument(doc: Document): Promise<void> {
    if (!doc || !doc.fonts) return
    const rec = await this.getRecord()
    if (!rec) {
      this.removeFromDocument(doc)
      return
    }
    const current = this.docFaces.get(doc)
    if (current && current.version === this.version) return

    const FontFaceCtor = getFontFaceCtor(doc)
    if (!FontFaceCtor) return

    const expectedVersion = this.version
    const face = new FontFaceCtor(CUSTOM_FONT_FAMILY, rec.data.slice(0), { display: 'swap' })
    await face.load()
    if (this.version !== expectedVersion || !this.cachedRecord) return
    this.replaceFaceOnDocument(doc, face, expectedVersion)
  }

  removeFromDocument(doc: Document): void {
    if (!doc || !doc.fonts) return
    const prev = this.docFaces.get(doc)
    if (prev) {
      doc.fonts.delete(prev.face)
      this.docFaces.delete(doc)
    }
  }

  private replaceFaceOnDocument(doc: Document, face: FontFace, version: number): void {
    const prev = this.docFaces.get(doc)
    if (prev) {
      doc.fonts.delete(prev.face)
    }
    doc.fonts.add(face)
    this.docFaces.set(doc, { version, face })
  }
}

export const customFontStore = new CustomFontStoreService()
