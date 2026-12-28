import { buildAuthHeaders } from '../api/client'
import type { FoliateBook, FoliateTocItem, View as FoliateViewElement } from 'foliate-js/view.js'
import { customFontStore, ensureWenKaiOnDocument } from '../services/customFontStore'
import type { ReaderFontFamily, ReaderMode, ReaderThemeSpec } from '../stores/readerPrefs'
import { computeEpubMargin } from '../utils/mobile'

export interface FoliateRelocateDetail {
  cfi?: string
  fraction?: number
  tocItem?: { label?: string; href?: string; id?: number | string }
  index?: number
}

export interface FlattenedTocEntry {
  index: number
  title: string
  href: string
  level: number
}

export interface EpubStyleOptions {
  theme: ReaderThemeSpec
  fontFamily?: ReaderFontFamily
  fontFamilyCss: string
  customFontVersion?: number
  fontSize: number
  lineHeight: number
  paragraphSpacing: number
  mode: ReaderMode
}

export type EpubLoadMode = 'range' | 'blob'

const RANGE_BLOCK_SIZE = 128 * 1024
const MAX_CACHED_BLOCKS = 24
const RANGE_MIN_FILE_BYTES = 256 * 1024

/**
 * Block-cached HTTP Range reader implementing zip.js's minimal Reader interface
 * so foliate-js can stream large EPUB files with `Authorization: Bearer` headers.
 */
class AuthRangeZipReader {
  readonly size: number
  initialized = false
  private readonly url: string
  private readonly headers: Record<string, string>
  private readonly signal?: AbortSignal
  private readonly blockCache = new Map<number, Uint8Array>()

  constructor(url: string, size: number, headers: Record<string, string>, signal?: AbortSignal) {
    this.url = url
    this.size = size
    this.headers = headers
    this.signal = signal
  }

  async init(): Promise<void> {
    this.initialized = true
  }

  async readUint8Array(offset: number, length: number): Promise<Uint8Array> {
    if (length <= 0 || offset >= this.size) return new Uint8Array(0)
    const end = Math.min(this.size, offset + length)
    const out = new Uint8Array(end - offset)
    let cursor = offset
    let written = 0

    while (cursor < end) {
      const blockIdx = Math.floor(cursor / RANGE_BLOCK_SIZE)
      const blockStart = blockIdx * RANGE_BLOCK_SIZE
      const block = await this.fetchBlock(blockIdx, blockStart)
      const sliceStart = cursor - blockStart
      const take = Math.min(end - cursor, block.byteLength - sliceStart)
      if (take <= 0) break
      out.set(block.subarray(sliceStart, sliceStart + take), written)
      cursor += take
      written += take
    }

    return written === out.byteLength ? out : out.subarray(0, written)
  }

  clear(): void {
    this.blockCache.clear()
  }

  private async fetchBlock(blockIdx: number, blockStart: number): Promise<Uint8Array> {
    const cached = this.blockCache.get(blockIdx)
    if (cached) {
      // Touch LRU position
      this.blockCache.delete(blockIdx)
      this.blockCache.set(blockIdx, cached)
      return cached
    }

    const blockEnd = Math.min(this.size - 1, blockStart + RANGE_BLOCK_SIZE - 1)
    const res = await fetch(this.url, {
      headers: {
        ...this.headers,
        Range: `bytes=${blockStart}-${blockEnd}`,
      },
      signal: this.signal,
    })

    if (res.status !== 206 && res.status !== 200) {
      throw new Error(`Range request failed (HTTP ${res.status})`)
    }
    const buf = new Uint8Array(await res.arrayBuffer())
    const expectedLen = blockEnd - blockStart + 1
    const data =
      res.status === 200 && buf.byteLength > expectedLen
        ? buf.subarray(blockStart, blockEnd + 1)
        : buf

    this.blockCache.set(blockIdx, data)
    while (this.blockCache.size > MAX_CACHED_BLOCKS) {
      const oldestKey = this.blockCache.keys().next().value
      if (oldestKey === undefined) break
      this.blockCache.delete(oldestKey)
    }
    return data
  }
}

export function flattenEpubToc(toc: FoliateTocItem[] | undefined): FlattenedTocEntry[] {
  if (!toc || toc.length === 0) return []
  const result: FlattenedTocEntry[] = []
  const walk = (items: FoliateTocItem[], level: number) => {
    for (const item of items) {
      if (item.href) {
        result.push({
          index: result.length,
          title: item.label?.trim() || `章节 ${result.length + 1}`,
          href: item.href,
          level,
        })
      }
      if (item.subitems && item.subitems.length > 0) {
        walk(item.subitems, Math.min(level + 1, 5))
      }
    }
  }
  walk(toc, 0)
  return result
}

function buildInjectedCss(style: EpubStyleOptions): string {
  const { theme, fontFamilyCss, fontSize, lineHeight, paragraphSpacing } = style
  return `
    :root, html, body {
      background: ${theme.bg} !important;
      color: ${theme.fg} !important;
      font-family: ${fontFamilyCss} !important;
      font-size: ${fontSize}px !important;
      line-height: ${lineHeight} !important;
      -webkit-text-size-adjust: 100%;
      text-size-adjust: 100%;
    }
    body {
      -webkit-font-smoothing: antialiased;
      text-rendering: optimizeLegibility;
      overflow-wrap: break-word;
    }
    p, li, blockquote {
      color: ${theme.fg} !important;
      line-height: ${lineHeight} !important;
    }
    p {
      margin-top: 0 !important;
      margin-bottom: ${paragraphSpacing}em !important;
    }
    h1, h2, h3, h4, h5, h6 {
      color: ${theme.fg} !important;
      line-height: 1.35 !important;
    }
    a, a:link, a:visited {
      color: ${theme.accent} !important;
    }
    img, svg {
      max-width: 100% !important;
      height: auto !important;
    }
    ::selection {
      background: ${theme.isDark ? 'rgba(96, 165, 250, 0.35)' : 'rgba(37, 99, 235, 0.2)'};
    }
  `
}

async function probeRangeSupport(
  url: string,
  headers: Record<string, string>,
  signal?: AbortSignal,
): Promise<number | null> {
  try {
    const res = await fetch(url, {
      method: 'GET',
      headers: { ...headers, Range: 'bytes=0-0' },
      signal,
    })
    if (res.status !== 206) {
      await res.body?.cancel().catch(() => undefined)
      return null
    }
    const contentRange = res.headers.get('Content-Range') ?? ''
    await res.body?.cancel().catch(() => undefined)
    const match = /\/(\d+)$/.exec(contentRange.trim())
    if (!match) return null
    const total = Number(match[1])
    return Number.isFinite(total) && total > 0 ? total : null
  } catch {
    return null
  }
}

export class FoliateEpubController {
  private view: FoliateViewElement | null = null
  private currentBook: FoliateBook | null = null
  private rangeReader: AuthRangeZipReader | null = null
  private zipClose: (() => Promise<void>) | null = null
  private onRelocateHandler: ((ev: Event) => void) | null = null
  private onLoadHandler: ((ev: Event) => void) | null = null
  private onKeydownHandler: ((ev: KeyboardEvent) => void) | null = null
  private abortController: AbortController | null = null
  private lastStyle: EpubStyleOptions | null = null
  private sectionDocs = new Set<Document>()

  async mountFromUrl(
    container: HTMLElement,
    url: string,
    options: {
      initialCfi?: string | null
      style: EpubStyleOptions
      onRelocate?: (detail: FoliateRelocateDetail) => void
      onTocLoaded?: (toc: FlattenedTocEntry[]) => void
      onMode?: (mode: EpubLoadMode) => void
      onKeydown?: (ev: KeyboardEvent) => void
    },
  ): Promise<{ mode: EpubLoadMode; toc: FlattenedTocEntry[] }> {
    await import('foliate-js/view.js')
    this.destroy()

    const abort = new AbortController()
    this.abortController = abort
    const headers = buildAuthHeaders()

    let mode: EpubLoadMode = 'blob'
    let openedBook: File | FoliateBook

    const totalSize = await probeRangeSupport(url, headers, abort.signal)
    if (totalSize !== null && totalSize >= RANGE_MIN_FILE_BYTES) {
      try {
        openedBook = await this.openRangeEpub(url, totalSize, headers, abort.signal)
        mode = 'range'
      } catch {
        // Gracefully fall back to full authenticated Blob download if range parsing fails
        this.rangeReader?.clear()
        this.rangeReader = null
        await this.zipClose?.().catch(() => undefined)
        this.zipClose = null
        openedBook = await this.fetchBlobAsFile(url, headers, abort.signal)
        mode = 'blob'
      }
    } else {
      openedBook = await this.fetchBlobAsFile(url, headers, abort.signal)
      mode = 'blob'
    }

    if (abort.signal.aborted) {
      throw new DOMException('Aborted', 'AbortError')
    }

    options.onMode?.(mode)
    const toc = await this.attachView(container, openedBook, options)
    options.onTocLoaded?.(toc)
    return { mode, toc }
  }

  async mount(
    container: HTMLElement,
    file: File | Blob,
    options: {
      initialCfi?: string | null
      style?: EpubStyleOptions
      onRelocate?: (detail: FoliateRelocateDetail) => void
      onTocLoaded?: (toc: FlattenedTocEntry[]) => void
      onKeydown?: (ev: KeyboardEvent) => void
    } = {},
  ): Promise<FlattenedTocEntry[]> {
    await import('foliate-js/view.js')
    this.destroy()

    const epubFile =
      file instanceof File ? file : new File([file], 'book.epub', { type: 'application/epub+zip' })
    const toc = await this.attachView(container, epubFile, options)
    options.onTocLoaded?.(toc)
    return toc
  }

  private async openRangeEpub(
    url: string,
    totalSize: number,
    headers: Record<string, string>,
    signal: AbortSignal,
  ): Promise<FoliateBook> {
    const [{ configure, ZipReader, TextWriter, BlobWriter }, { EPUB }] = await Promise.all([
      import('foliate-js/vendor/zip.js'),
      import('foliate-js/epub.js'),
    ])
    configure({ useWebWorkers: false })

    const rangeReader = new AuthRangeZipReader(url, totalSize, headers, signal)
    const zipReader = new ZipReader(rangeReader)
    const entries = await zipReader.getEntries()
    const map = new Map(entries.map((entry) => [entry.filename, entry]))

    const loadText = async (name: string): Promise<string | null> => {
      const entry = map.get(name)
      return entry ? await entry.getData<string>(new TextWriter()) : null
    }
    const loadBlob = async (name: string, type?: string): Promise<Blob | null> => {
      const entry = map.get(name)
      return entry ? await entry.getData<Blob>(new BlobWriter(type)) : null
    }
    const getSize = (name: string): number => map.get(name)?.uncompressedSize ?? 0

    this.rangeReader = rangeReader
    this.zipClose = () => zipReader.close()

    return await new EPUB({ loadText, loadBlob, getSize }).init()
  }

  private async fetchBlobAsFile(
    url: string,
    headers: Record<string, string>,
    signal: AbortSignal,
  ): Promise<File> {
    const res = await fetch(url, { headers, signal })
    if (!res.ok) throw new Error(`加载 EPUB 失败 (HTTP ${res.status})`)
    const blob = await res.blob()
    return new File([blob], 'book.epub', { type: 'application/epub+zip' })
  }

  private async attachView(
    container: HTMLElement,
    target: File | FoliateBook,
    options: {
      initialCfi?: string | null
      style?: EpubStyleOptions
      onRelocate?: (detail: FoliateRelocateDetail) => void
      onKeydown?: (ev: KeyboardEvent) => void
    },
  ): Promise<FlattenedTocEntry[]> {
    const view = document.createElement('foliate-view') as FoliateViewElement
    view.style.width = '100%'
    view.style.height = '100%'
    view.style.display = 'block'

    this.onRelocateHandler = (ev: Event) => {
      const detail = (ev as CustomEvent<FoliateRelocateDetail>).detail ?? {}
      options.onRelocate?.(detail)
    }
    view.addEventListener('relocate', this.onRelocateHandler)

    this.onKeydownHandler = options.onKeydown ?? null
    this.onLoadHandler = (ev: Event) => {
      const doc = (ev as CustomEvent<{ doc?: Document }>).detail?.doc
      if (doc) {
        this.sectionDocs.add(doc)
        if (this.onKeydownHandler) {
          doc.addEventListener('keydown', this.onKeydownHandler)
        }
      }
      if (this.lastStyle) {
        this.applyStyles(this.lastStyle)
      }
    }
    view.addEventListener('load', this.onLoadHandler)

    container.replaceChildren(view)
    this.view = view

    await view.open(target)
    this.currentBook = view.book ?? null
    // Sandbox defense-in-depth note (foliate-js@1.0.1):
    // Both paginator.js:232-234 and fixed-layout.js:85-87 hardcode
    // `sandbox="allow-same-origin allow-scripts"` on internal/private iframes
    // because WebKit bug https://bugs.webkit.org/show_bug.cgi?id=218086 breaks
    // events without `allow-scripts`, and foliate-js directly accesses
    // `iframe.contentDocument` (requiring `allow-same-origin`).
    // Dropping either attribute breaks rendering/events on WebKit/iOS PWA.
    // Mitigations kept intact: epub.js defaults `allowScript = false` (line 712)
    // and host CSP enforces `script-src 'self'` (inherited by blob: iframes).

    if (options.style) {
      this.applyStyles(options.style)
    }

    await view.init({
      lastLocation: options.initialCfi || undefined,
      showTextStart: !options.initialCfi,
    })

    if (options.style) {
      this.applyStyles(options.style)
    }

    return flattenEpubToc(view.book?.toc)
  }

  private async syncFontsToDoc(doc: Document, style: EpubStyleOptions): Promise<void> {
    if (!doc.defaultView) {
      this.sectionDocs.delete(doc)
      return
    }
    try {
      if (style.fontFamily === 'wenkai') {
        await ensureWenKaiOnDocument(doc)
      } else if (style.fontFamily === 'custom') {
        await customFontStore.ensureLoaded(doc)
      } else if (!customFontStore.hasCachedFont()) {
        customFontStore.removeFromDocument(doc)
      }
    } catch {
      // Keep reading smoothly with CSS fallback font stack if font loading fails
    }
  }

  private syncFontsToAllDocs(style: EpubStyleOptions): void {
    for (const doc of this.sectionDocs) {
      void this.syncFontsToDoc(doc, style)
    }
  }

  applyStyles(style: EpubStyleOptions): void {
    this.lastStyle = style
    this.syncFontsToAllDocs(style)
    const renderer = this.view?.renderer
    if (!renderer) return
    const targetFlow = style.mode === 'scroll' ? 'scrolled' : 'paginated'
    if (renderer.getAttribute('flow') !== targetFlow) {
      renderer.setAttribute('flow', targetFlow)
    }
    const viewportWidth = typeof window !== 'undefined' ? window.innerWidth : 1024
    const margin = computeEpubMargin(viewportWidth)
    const gap = viewportWidth <= 640 ? '4%' : '6%'
    renderer.setAttribute('gap', gap)
    renderer.setAttribute('margin', String(margin))
    renderer.setStyles?.(buildInjectedCss(style))
  }

  async next(): Promise<void> {
    await this.view?.next()
  }

  async prev(): Promise<void> {
    await this.view?.prev()
  }

  async nextSection(): Promise<void> {
    await this.view?.renderer?.nextSection?.()
  }

  async prevSection(): Promise<void> {
    await this.view?.renderer?.prevSection?.()
  }

  async goTo(target: string | number): Promise<void> {
    await this.view?.goTo(target)
  }

  async goToFraction(fraction: number): Promise<void> {
    await this.view?.goToFraction(Math.max(0, Math.min(1, fraction)))
  }

  destroy(): void {
    this.abortController?.abort()
    this.abortController = null
    if (this.view && this.onRelocateHandler) {
      this.view.removeEventListener('relocate', this.onRelocateHandler)
    }
    if (this.view && this.onLoadHandler) {
      this.view.removeEventListener('load', this.onLoadHandler)
    }
    try {
      this.view?.close()
    } catch {
      // ignore close errors on unmount
    }
    try {
      this.currentBook?.destroy?.()
    } catch {
      // ignore book destroy errors
    }
    this.rangeReader?.clear()
    this.rangeReader = null
    if (this.zipClose) {
      void this.zipClose().catch(() => undefined)
      this.zipClose = null
    }
    this.currentBook = null
    this.view?.remove()
    this.view = null
    this.sectionDocs.clear()
    this.onRelocateHandler = null
    this.onLoadHandler = null
    this.onKeydownHandler = null
  }
}
