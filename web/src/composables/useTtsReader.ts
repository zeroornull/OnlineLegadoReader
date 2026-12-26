import { computed, onBeforeUnmount, onMounted, ref } from 'vue'

export const TTS_RATES = [0.75, 1.0, 1.25, 1.5, 2.0] as const
export type TtsRate = (typeof TTS_RATES)[number]

export interface TtsVoiceOption {
  voiceURI: string
  name: string
  lang: string
  isChinese: boolean
}

export interface UseTtsReaderOptions {
  getParagraphs: () => ReadonlyArray<string>
  onParagraphChange?: (index: number) => void
  onChapterComplete?: () => void
}

function isSpeechSynthesisSupported(): boolean {
  return (
    typeof window !== 'undefined' &&
    'speechSynthesis' in window &&
    typeof window.SpeechSynthesisUtterance !== 'undefined'
  )
}

function voicePriority(voice: SpeechSynthesisVoice): number {
  const lang = (voice.lang || '').toLowerCase()
  if (lang === 'zh-cn' || lang === 'cmn-hans-cn') return 0
  if (lang.startsWith('zh-hans')) return 1
  if (lang.startsWith('zh-tw') || lang.startsWith('zh-hk') || lang.startsWith('zh-hant')) return 2
  if (lang.startsWith('zh')) return 3
  return 4
}

export function useTtsReader(options: UseTtsReaderOptions) {
  const supported = isSpeechSynthesisSupported()
  const voices = ref<SpeechSynthesisVoice[]>([])
  const selectedVoiceUri = ref<string>('')
  const rate = ref<TtsRate>(1.0)
  const isPlaying = ref(false)
  const isPaused = ref(false)
  const currentIndex = ref<number | null>(null)
  const statusMessage = ref('')

  let speakSeq = 0
  let voicesListenerAttached = false

  const voiceOptions = computed<TtsVoiceOption[]>(() =>
    voices.value.map((v) => ({
      voiceURI: v.voiceURI,
      name: v.name,
      lang: v.lang,
      isChinese: (v.lang || '').toLowerCase().startsWith('zh'),
    })),
  )

  const isActive = computed(() => isPlaying.value || isPaused.value)

  function refreshVoices() {
    if (!supported) return
    const raw = window.speechSynthesis.getVoices()
    const sorted = [...raw].sort((a, b) => {
      const pa = voicePriority(a)
      const pb = voicePriority(b)
      if (pa !== pb) return pa - pb
      if (a.localService !== b.localService) return a.localService ? -1 : 1
      return a.name.localeCompare(b.name)
    })
    voices.value = sorted
    if (sorted.length > 0) {
      const exists = sorted.some((v) => v.voiceURI === selectedVoiceUri.value)
      if (!exists) {
        selectedVoiceUri.value = sorted[0]?.voiceURI ?? ''
      }
    }
  }

  function findSelectedVoice(): SpeechSynthesisVoice | null {
    if (!selectedVoiceUri.value) return null
    return voices.value.find((v) => v.voiceURI === selectedVoiceUri.value) ?? null
  }

  function stop() {
    speakSeq += 1
    isPlaying.value = false
    isPaused.value = false
    currentIndex.value = null
    statusMessage.value = ''
    if (supported) {
      try {
        window.speechSynthesis.cancel()
      } catch {
        // ignore cancellation issues in restricted browsers
      }
    }
  }

  function speakAt(index: number) {
    if (!supported) {
      statusMessage.value = '当前浏览器不支持 Web Speech API 语音朗读。'
      return
    }
    const list = options.getParagraphs()
    if (list.length === 0) {
      statusMessage.value = '当前章节没有可朗读的正文段落。'
      stop()
      return
    }
    const clamped = Math.max(0, Math.min(list.length - 1, Math.trunc(index)))
    const text = (list[clamped] ?? '').trim()
    if (!text) {
      if (clamped < list.length - 1) {
        speakAt(clamped + 1)
      } else {
        stop()
        statusMessage.value = '本章朗读结束'
        options.onChapterComplete?.()
      }
      return
    }

    const token = ++speakSeq
    try {
      window.speechSynthesis.cancel()
    } catch {
      // ignore
    }

    const utterance = new window.SpeechSynthesisUtterance(text)
    utterance.rate = rate.value
    const chosenVoice = findSelectedVoice()
    if (chosenVoice) {
      utterance.voice = chosenVoice
      utterance.lang = chosenVoice.lang
    } else {
      utterance.lang = 'zh-CN'
    }

    currentIndex.value = clamped
    isPlaying.value = true
    isPaused.value = false
    statusMessage.value = ''
    options.onParagraphChange?.(clamped)

    utterance.onend = () => {
      if (token !== speakSeq) return
      const latest = options.getParagraphs()
      if (clamped < latest.length - 1) {
        speakAt(clamped + 1)
      } else {
        isPlaying.value = false
        isPaused.value = false
        currentIndex.value = null
        statusMessage.value = '本章朗读结束'
        options.onChapterComplete?.()
      }
    }

    utterance.onerror = (ev) => {
      if (token !== speakSeq) return
      if (ev.error === 'canceled' || ev.error === 'interrupted') return
      isPlaying.value = false
      isPaused.value = false
      currentIndex.value = null
      statusMessage.value = `语音朗读中断（${ev.error || '未知错误'}）`
    }

    try {
      window.speechSynthesis.speak(utterance)
    } catch {
      isPlaying.value = false
      isPaused.value = false
      currentIndex.value = null
      statusMessage.value = '无法启动语音合成，请检查浏览器语音设置。'
    }
  }

  function play(startIndex?: number) {
    if (!supported) {
      statusMessage.value = '当前浏览器不支持 Web Speech API 语音朗读。'
      return
    }
    if (startIndex !== undefined) {
      speakAt(startIndex)
      return
    }
    if (isPaused.value) {
      resume()
      return
    }
    speakAt(currentIndex.value ?? 0)
  }

  function pause() {
    if (!supported || !isPlaying.value) return
    try {
      window.speechSynthesis.pause()
      isPlaying.value = false
      isPaused.value = true
    } catch {
      stop()
    }
  }

  function resume() {
    if (!supported || !isPaused.value) return
    try {
      window.speechSynthesis.resume()
      isPlaying.value = true
      isPaused.value = false
    } catch {
      if (currentIndex.value !== null) {
        speakAt(currentIndex.value)
      }
    }
  }

  function togglePlayPause() {
    if (isPlaying.value) {
      pause()
    } else if (isPaused.value) {
      resume()
    } else {
      play()
    }
  }

  function prevParagraph() {
    const list = options.getParagraphs()
    if (list.length === 0) return
    const nextIdx = Math.max(0, (currentIndex.value ?? 0) - 1)
    speakAt(nextIdx)
  }

  function nextParagraph() {
    const list = options.getParagraphs()
    if (list.length === 0) return
    const nextIdx = Math.min(list.length - 1, (currentIndex.value ?? -1) + 1)
    speakAt(nextIdx)
  }

  function setRate(nextRate: TtsRate) {
    rate.value = nextRate
    if (isPlaying.value && currentIndex.value !== null) {
      speakAt(currentIndex.value)
    }
  }

  function setVoiceUri(uri: string) {
    selectedVoiceUri.value = uri
    if (isPlaying.value && currentIndex.value !== null) {
      speakAt(currentIndex.value)
    }
  }

  onMounted(() => {
    if (!supported) return
    refreshVoices()
    try {
      window.speechSynthesis.addEventListener('voiceschanged', refreshVoices)
      voicesListenerAttached = true
    } catch {
      // ignore older engines without addEventListener on speechSynthesis
    }
  })

  onBeforeUnmount(() => {
    stop()
    if (supported && voicesListenerAttached) {
      try {
        window.speechSynthesis.removeEventListener('voiceschanged', refreshVoices)
      } catch {
        // ignore
      }
      voicesListenerAttached = false
    }
  })

  return {
    supported,
    voiceOptions,
    selectedVoiceUri,
    rate,
    isPlaying,
    isPaused,
    isActive,
    currentIndex,
    statusMessage,
    play,
    pause,
    resume,
    stop,
    togglePlayPause,
    prevParagraph,
    nextParagraph,
    setRate,
    setVoiceUri,
  }
}
