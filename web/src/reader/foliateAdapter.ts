/**
 * Thin TypeScript adapter around foliate-js (<foliate-view>) for EPUB rendering & CFI tracking.
 */
export interface FoliateRelocateDetail {
  cfi?: string
  fraction?: number
  tocItem?: { label?: string; href?: string }
}

interface FoliateViewElement extends HTMLElement {
  open: (book: File | Blob | string) => Promise<void>
  init: (opts?: { lastLocation?: string }) => Promise<void>
  next: () => Promise<void>
  prev: () => Promise<void>
  goTo: (target: string | number) => Promise<void>
  close: () => void
}

export class FoliateEpubController {
  private view: FoliateViewElement | null = null
  private onRelocateHandler: ((ev: Event) => void) | null = null

  async mount(
    container: HTMLElement,
    file: File | Blob,
    options: {
      initialCfi?: string | null
      onRelocate?: (detail: FoliateRelocateDetail) => void
    } = {},
  ): Promise<void> {
    await import('foliate-js/view.js')

    this.destroy()

    const view = document.createElement('foliate-view') as FoliateViewElement
    view.style.width = '100%'
    view.style.height = '100%'
    view.style.display = 'block'

    this.onRelocateHandler = (ev: Event) => {
      const detail = (ev as CustomEvent<FoliateRelocateDetail>).detail ?? {}
      options.onRelocate?.(detail)
    }
    view.addEventListener('relocate', this.onRelocateHandler)

    container.replaceChildren(view)
    this.view = view

    const epubFile = file instanceof File ? file : new File([file], 'book.epub', { type: 'application/epub+zip' })
    await view.open(epubFile)
    await view.init({ lastLocation: options.initialCfi ?? undefined })
  }

  async next(): Promise<void> {
    await this.view?.next()
  }

  async prev(): Promise<void> {
    await this.view?.prev()
  }

  async goTo(target: string | number): Promise<void> {
    await this.view?.goTo(target)
  }

  destroy(): void {
    if (this.view && this.onRelocateHandler) {
      this.view.removeEventListener('relocate', this.onRelocateHandler)
    }
    try {
      this.view?.close()
    } catch {
      // ignore close errors on unmount
    }
    this.view?.remove()
    this.view = null
    this.onRelocateHandler = null
  }
}
