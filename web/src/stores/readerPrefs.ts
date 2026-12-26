import { ref, watch } from 'vue'
import { defineStore } from 'pinia'

export type ReaderTheme = 'light' | 'sepia' | 'dark'
export type ReaderMode = 'scroll' | 'paged'

const STORAGE_KEY = 'or_reader_prefs'

interface PrefsState {
  theme: ReaderTheme
  fontSize: number
  lineHeight: number
  mode: ReaderMode
}

function loadPrefs(): PrefsState {
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    if (raw) {
      const parsed = JSON.parse(raw) as Partial<PrefsState>
      return {
        theme: parsed.theme ?? 'sepia',
        fontSize: parsed.fontSize ?? 18,
        lineHeight: parsed.lineHeight ?? 1.8,
        mode: parsed.mode ?? 'scroll',
      }
    }
  } catch {
    // ignore storage errors
  }
  return { theme: 'sepia', fontSize: 18, lineHeight: 1.8, mode: 'scroll' }
}

export const useReaderPrefsStore = defineStore('readerPrefs', () => {
  const initial = loadPrefs()
  const theme = ref<ReaderTheme>(initial.theme)
  const fontSize = ref<number>(initial.fontSize)
  const lineHeight = ref<number>(initial.lineHeight)
  const mode = ref<ReaderMode>(initial.mode)

  watch([theme, fontSize, lineHeight, mode], () => {
    const snapshot: PrefsState = {
      theme: theme.value,
      fontSize: fontSize.value,
      lineHeight: lineHeight.value,
      mode: mode.value,
    }
    localStorage.setItem(STORAGE_KEY, JSON.stringify(snapshot))
  })

  return { theme, fontSize, lineHeight, mode }
})
