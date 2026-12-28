import { computed, ref, watch } from 'vue'
import { defineStore } from 'pinia'
import {
  customFontStore,
  ensureWenKaiOnDocument,
  type CustomFontMeta,
} from '../services/customFontStore'
import {
  FONT_FAMILY_CSS,
  normalizeReaderFontFamily,
  READER_FONT_OPTIONS,
  type ReaderFontFamily,
  type ReaderFontOption,
} from '../utils/readerFonts'

export type ReaderTheme = 'light' | 'sepia' | 'green' | 'dark' | 'amoled'
export type ReaderMode = 'scroll' | 'paged'
export type UiTheme = 'system' | 'light' | 'dark'
export type WebFontStatus = 'idle' | 'loading' | 'loaded' | 'error'
export { FONT_FAMILY_CSS, READER_FONT_OPTIONS, type ReaderFontFamily, type ReaderFontOption }

export interface ReaderThemeSpec {
  id: ReaderTheme
  label: string
  bg: string
  fg: string
  muted: string
  border: string
  accent: string
  isDark: boolean
}

export const READER_THEMES: ReadonlyArray<ReaderThemeSpec> = [
  {
    id: 'light',
    label: '纸白',
    bg: '#fcfcfa',
    fg: '#1f2937',
    muted: '#64748b',
    border: '#e5e7eb',
    accent: '#2563eb',
    isDark: false,
  },
  {
    id: 'sepia',
    label: '暖纸',
    bg: '#f5ecd7',
    fg: '#3b2e1c',
    muted: '#7a684e',
    border: '#dfd2b5',
    accent: '#9a5b13',
    isDark: false,
  },
  {
    id: 'green',
    label: '护眼绿',
    bg: '#e5f0e2',
    fg: '#223326',
    muted: '#57705d',
    border: '#c7d9c2',
    accent: '#2f7a46',
    isDark: false,
  },
  {
    id: 'dark',
    label: '深灰',
    bg: '#161b22',
    fg: '#c9d1d9',
    muted: '#8b949e',
    border: '#30363d',
    accent: '#60a5fa',
    isDark: true,
  },
  {
    id: 'amoled',
    label: '纯黑',
    bg: '#000000',
    fg: '#b8bec6',
    muted: '#6e7681',
    border: '#21262d',
    accent: '#60a5fa',
    isDark: true,
  },
]

const STORAGE_KEY = 'or_reader_prefs'

interface PrefsState {
  theme: ReaderTheme
  fontFamily: ReaderFontFamily
  fontSize: number
  lineHeight: number
  paragraphSpacing: number
  pageWidth: number
  textIndent: boolean
  mode: ReaderMode
  autoHideToolbar: boolean
  silentFallback: boolean
  uiTheme: UiTheme
}

const DEFAULTS: PrefsState = {
  theme: 'sepia',
  fontFamily: 'serif',
  fontSize: 18,
  lineHeight: 1.85,
  paragraphSpacing: 0.9,
  pageWidth: 760,
  textIndent: true,
  mode: 'scroll',
  autoHideToolbar: true,
  silentFallback: true,
  uiTheme: 'system',
}

function clamp(n: number, min: number, max: number, fallback: number): number {
  return typeof n === 'number' && Number.isFinite(n) ? Math.min(max, Math.max(min, n)) : fallback
}

function loadPrefs(): PrefsState {
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    if (!raw) return { ...DEFAULTS }
    const p = JSON.parse(raw) as Partial<PrefsState>
    const validThemes: ReaderTheme[] = ['light', 'sepia', 'green', 'dark', 'amoled']
    const validModes: ReaderMode[] = ['scroll', 'paged']
    const validUiThemes: UiTheme[] = ['system', 'light', 'dark']
    return {
      theme: p.theme && validThemes.includes(p.theme) ? p.theme : DEFAULTS.theme,
      fontFamily: normalizeReaderFontFamily(p.fontFamily, DEFAULTS.fontFamily),
      fontSize: clamp(p.fontSize ?? DEFAULTS.fontSize, 13, 32, DEFAULTS.fontSize),
      lineHeight: clamp(p.lineHeight ?? DEFAULTS.lineHeight, 1.3, 2.6, DEFAULTS.lineHeight),
      paragraphSpacing: clamp(p.paragraphSpacing ?? DEFAULTS.paragraphSpacing, 0.2, 2.2, DEFAULTS.paragraphSpacing),
      pageWidth: clamp(p.pageWidth ?? DEFAULTS.pageWidth, 560, 1120, DEFAULTS.pageWidth),
      textIndent: typeof p.textIndent === 'boolean' ? p.textIndent : DEFAULTS.textIndent,
      mode: p.mode && validModes.includes(p.mode) ? p.mode : DEFAULTS.mode,
      autoHideToolbar: typeof p.autoHideToolbar === 'boolean' ? p.autoHideToolbar : DEFAULTS.autoHideToolbar,
      silentFallback: typeof p.silentFallback === 'boolean' ? p.silentFallback : DEFAULTS.silentFallback,
      uiTheme: p.uiTheme && validUiThemes.includes(p.uiTheme) ? p.uiTheme : DEFAULTS.uiTheme,
    }
  } catch {
    return { ...DEFAULTS }
  }
}

export const useReaderPrefsStore = defineStore('readerPrefs', () => {
  const initial = loadPrefs()
  const theme = ref<ReaderTheme>(initial.theme)
  const fontFamily = ref<ReaderFontFamily>(initial.fontFamily)
  const fontSize = ref<number>(initial.fontSize)
  const lineHeight = ref<number>(initial.lineHeight)
  const paragraphSpacing = ref<number>(initial.paragraphSpacing)
  const pageWidth = ref<number>(initial.pageWidth)
  const textIndent = ref<boolean>(initial.textIndent)
  const mode = ref<ReaderMode>(initial.mode)
  const autoHideToolbar = ref<boolean>(initial.autoHideToolbar)
  const silentFallback = ref<boolean>(initial.silentFallback)
  const uiTheme = ref<UiTheme>(initial.uiTheme)

  const wenkaiStatus = ref<WebFontStatus>('idle')
  const wenkaiError = ref('')
  const customFontMeta = ref<CustomFontMeta | null>(null)
  const customFontBusy = ref(false)
  const customFontError = ref('')
  const customFontVersion = ref(customFontStore.getVersion())

  const themeSpec = computed<ReaderThemeSpec>(
    () => READER_THEMES.find((item) => item.id === theme.value) ?? READER_THEMES[1],
  )
  const fontFamilyCss = computed<string>(() => FONT_FAMILY_CSS[fontFamily.value])

  async function ensureWenKaiLoaded(forceRetry = false) {
    if (typeof document === 'undefined') return
    if (!forceRetry && (wenkaiStatus.value === 'loading' || wenkaiStatus.value === 'loaded')) {
      return
    }
    wenkaiStatus.value = 'loading'
    wenkaiError.value = ''
    try {
      await ensureWenKaiOnDocument(document, forceRetry)
      wenkaiStatus.value = 'loaded'
    } catch {
      wenkaiStatus.value = 'error'
      wenkaiError.value = '加载失败，已回退到系统楷体'
    }
  }

  async function refreshCustomFontMeta() {
    const meta = await customFontStore.getMeta()
    customFontMeta.value = meta
    if (!meta && fontFamily.value === 'custom') {
      fontFamily.value = 'serif'
    }
  }

  async function ensureCustomFontLoaded() {
    if (typeof document === 'undefined') return
    try {
      const meta = await customFontStore.ensureLoaded(document)
      customFontMeta.value = meta
      if (!meta && fontFamily.value === 'custom') {
        fontFamily.value = 'serif'
        return
      }
      customFontError.value = ''
    } catch {
      customFontError.value = '自定义字体加载失败，已回退到默认衬线字体'
      if (fontFamily.value === 'custom') {
        fontFamily.value = 'serif'
      }
    }
  }

  async function uploadCustomFont(file: File): Promise<boolean> {
    customFontBusy.value = true
    customFontError.value = ''
    try {
      const meta = await customFontStore.saveFontFile(file)
      customFontMeta.value = meta
      customFontVersion.value = customFontStore.getVersion()
      fontFamily.value = 'custom'
      return true
    } catch (err) {
      customFontError.value = err instanceof Error ? err.message : '自定义字体上传失败'
      return false
    } finally {
      customFontBusy.value = false
    }
  }

  async function removeCustomFont() {
    customFontBusy.value = true
    customFontError.value = ''
    try {
      await customFontStore.removeFont()
      customFontMeta.value = null
      customFontVersion.value = customFontStore.getVersion()
      if (fontFamily.value === 'custom') {
        fontFamily.value = 'serif'
      }
    } finally {
      customFontBusy.value = false
    }
  }

  function resetDefaults() {
    theme.value = DEFAULTS.theme
    fontFamily.value = DEFAULTS.fontFamily
    fontSize.value = DEFAULTS.fontSize
    lineHeight.value = DEFAULTS.lineHeight
    paragraphSpacing.value = DEFAULTS.paragraphSpacing
    pageWidth.value = DEFAULTS.pageWidth
    textIndent.value = DEFAULTS.textIndent
    mode.value = DEFAULTS.mode
    autoHideToolbar.value = DEFAULTS.autoHideToolbar
    silentFallback.value = DEFAULTS.silentFallback
  }

  function applyUiTheme() {
    if (typeof document === 'undefined') return
    document.documentElement.dataset.uiTheme = uiTheme.value
  }

  watch(
    [
      theme,
      fontFamily,
      fontSize,
      lineHeight,
      paragraphSpacing,
      pageWidth,
      textIndent,
      mode,
      autoHideToolbar,
      silentFallback,
      uiTheme,
    ],
    () => {
      const snapshot: PrefsState = {
        theme: theme.value,
        fontFamily: fontFamily.value,
        fontSize: fontSize.value,
        lineHeight: lineHeight.value,
        paragraphSpacing: paragraphSpacing.value,
        pageWidth: pageWidth.value,
        textIndent: textIndent.value,
        mode: mode.value,
        autoHideToolbar: autoHideToolbar.value,
        silentFallback: silentFallback.value,
        uiTheme: uiTheme.value,
      }
      try {
        localStorage.setItem(STORAGE_KEY, JSON.stringify(snapshot))
      } catch {
        // ignore quota errors
      }
      applyUiTheme()
    },
    { immediate: true },
  )

  watch(
    fontFamily,
    (next) => {
      if (next === 'wenkai') {
        void ensureWenKaiLoaded()
      } else if (next === 'custom') {
        void ensureCustomFontLoaded()
      }
    },
    { immediate: true },
  )

  return {
    theme,
    fontFamily,
    fontSize,
    lineHeight,
    paragraphSpacing,
    pageWidth,
    textIndent,
    mode,
    autoHideToolbar,
    silentFallback,
    uiTheme,
    themeSpec,
    fontFamilyCss,
    wenkaiStatus,
    wenkaiError,
    customFontMeta,
    customFontBusy,
    customFontError,
    customFontVersion,
    ensureWenKaiLoaded,
    refreshCustomFontMeta,
    ensureCustomFontLoaded,
    uploadCustomFont,
    removeCustomFont,
    resetDefaults,
  }
})
