export type UiThemeMode = 'system' | 'light' | 'dark'
export type SwipeDirection = 'left' | 'right' | null

export const LIGHT_APP_THEME_COLOR = '#f4f6f9'
export const DARK_APP_THEME_COLOR = '#0b1120'

const HEX_COLOR_RE = /^#[0-9a-fA-F]{3}(?:[0-9a-fA-F]{3})?$/

function normalizeRoutePath(rawPath: string): string {
  const withoutHash = rawPath.split('#')[0] ?? ''
  const withoutQuery = withoutHash.split('?')[0] ?? ''
  const trimmed = withoutQuery.trim()
  if (!trimmed) return '/'
  const withLeadingSlash = trimmed.startsWith('/') ? trimmed : `/${trimmed}`
  if (withLeadingSlash.length > 1 && withLeadingSlash.endsWith('/')) {
    return withLeadingSlash.replace(/\/+$/, '') || '/'
  }
  return withLeadingSlash
}

/**
 * Determines whether the mobile bottom navigation bar should be rendered.
 * Hidden whenever unauthenticated, on auth pages (/login), or inside the reader (/read/...).
 */
export function shouldShowMobileBottomNav(path: string, isAuthenticated: boolean): boolean {
  if (!isAuthenticated) return false
  const normalized = normalizeRoutePath(path).toLowerCase()
  if (normalized === '/login' || normalized.startsWith('/login/')) return false
  if (normalized === '/read' || normalized.startsWith('/read/')) return false
  return true
}

/**
 * Resolves the browser chrome `theme-color` meta value matching either the active
 * reader paper/dark background or the app shell light/dark surface background.
 */
export function resolveThemeColor(options: {
  uiTheme: UiThemeMode
  prefersDark?: boolean
  isReaderRoute?: boolean
  readerBg?: string | null
}): string {
  if (options.isReaderRoute && typeof options.readerBg === 'string') {
    const candidate = options.readerBg.trim()
    if (HEX_COLOR_RE.test(candidate)) {
      return candidate.toLowerCase()
    }
  }
  const isDark =
    options.uiTheme === 'dark' ||
    (options.uiTheme === 'system' && Boolean(options.prefersDark))
  return isDark ? DARK_APP_THEME_COLOR : LIGHT_APP_THEME_COLOR
}

/**
 * Computes the column width for paged text mode while respecting actual
 * safe-area horizontal padding instead of a hardcoded 32px deduction.
 */
export function computePagedInnerWidth(
  viewportWidth: number,
  horizontalPadding: number,
  maxPageWidth: number,
  minWidth = 220,
): number {
  const safeViewport = Number.isFinite(viewportWidth) ? Math.max(0, viewportWidth) : 0
  const safePadding = Number.isFinite(horizontalPadding) ? Math.max(0, horizontalPadding) : 0
  const safeMax = Number.isFinite(maxPageWidth) ? Math.max(minWidth, maxPageWidth) : 760
  const available = safeViewport - safePadding
  if (available <= 0) return minWidth
  if (available < minWidth) return Math.floor(available)
  return Math.floor(Math.min(available, safeMax))
}

/**
 * Returns comfortable EPUB horizontal page margins tuned for phone, tablet, and desktop widths.
 */
export function computeEpubMargin(viewportWidth: number): number {
  if (!Number.isFinite(viewportWidth) || viewportWidth <= 0) return 44
  if (viewportWidth <= 640) return 20
  if (viewportWidth <= 768) return 32
  return 44
}

/**
 * Classifies a touch gesture as a horizontal page-turn swipe while ignoring
 * vertical scrolling, short taps, and slow drags.
 */
export function detectSwipeDirection(
  dx: number,
  dy: number,
  elapsedMs: number,
  minDistance = 48,
  maxElapsedMs = 650,
): SwipeDirection {
  if (!Number.isFinite(dx) || !Number.isFinite(dy) || !Number.isFinite(elapsedMs)) return null
  if (elapsedMs < 0 || elapsedMs > maxElapsedMs) return null
  const absX = Math.abs(dx)
  const absY = Math.abs(dy)
  if (absX < minDistance) return null
  if (absX <= absY * 1.4) return null
  return dx < 0 ? 'left' : 'right'
}
