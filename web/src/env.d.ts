/// <reference types="vite/client" />

declare module 'foliate-js/view.js' {
  export interface FoliateTocItem {
    label?: string
    href?: string
    id?: number | string
    subitems?: FoliateTocItem[]
  }

  export interface FoliateBook {
    toc?: FoliateTocItem[]
    metadata?: {
      title?: string | Record<string, string>
      author?: string | { name?: string } | Array<string | { name?: string }>
      language?: string | string[]
    }
    dir?: string
    sections?: Array<{ id?: string; href?: string; linear?: string }>
    destroy?: () => void
  }

  export class View extends HTMLElement {
    book?: FoliateBook
    renderer?: HTMLElement & {
      setStyles?: (styles: string | [string, string]) => void
      prevSection?: () => Promise<void>
      nextSection?: () => Promise<void>
      prev?: (distance?: number) => Promise<void>
      next?: (distance?: number) => Promise<void>
      goTo?: (target: unknown) => Promise<void>
      getContents?: () => Array<{ index: number; doc: Document }>
    }
    open(book: File | Blob | string | FoliateBook): Promise<void>
    init(opts?: { lastLocation?: string; showTextStart?: boolean }): Promise<void>
    next(distance?: number): Promise<void>
    prev(distance?: number): Promise<void>
    goTo(target: string | number): Promise<unknown>
    goToFraction(frac: number): Promise<void>
    close(): void
  }

  export const makeBook: (file: File | Blob | string) => Promise<FoliateBook>
}

declare module 'foliate-js/epub.js' {
  import type { FoliateBook } from 'foliate-js/view.js'

  export interface EpubLoader {
    entries?: unknown[]
    loadText: (name: string) => Promise<string | null>
    loadBlob: (name: string, type?: string) => Promise<Blob | null>
    getSize: (name: string) => number
  }

  export class EPUB implements FoliateBook {
    toc?: FoliateBook['toc']
    metadata?: FoliateBook['metadata']
    dir?: string
    sections?: FoliateBook['sections']
    constructor(loader: EpubLoader)
    init(): Promise<this>
    getCover(): Promise<Blob | null>
    destroy(): void
  }
}

declare module 'foliate-js/vendor/zip.js' {
  export interface ZipReaderInput {
    size: number
    initialized?: boolean
    init?: () => Promise<void>
    readUint8Array: (offset: number, length: number) => Promise<Uint8Array>
  }

  export interface ZipEntry {
    filename: string
    uncompressedSize: number
    getData: <T>(writer: unknown) => Promise<T>
  }

  export function configure(options: { useWebWorkers?: boolean }): void

  export class BlobReader {
    size: number
    constructor(blob: Blob)
    readUint8Array(offset: number, length: number): Promise<Uint8Array>
  }

  export class TextWriter {
    constructor(encoding?: string)
  }

  export class BlobWriter {
    constructor(mimeString?: string)
  }

  export class ZipReader {
    constructor(reader: ZipReaderInput | BlobReader)
    getEntries(): Promise<ZipEntry[]>
    close(): Promise<void>
  }
}
