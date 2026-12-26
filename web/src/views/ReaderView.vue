<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { api, type TxtChapterMeta } from '../api/client'
import { FoliateEpubController } from '../reader/foliateAdapter'
import { useReaderPrefsStore } from '../stores/readerPrefs'

const route = useRoute()
const prefs = useReaderPrefsStore()

const bookId = computed(() => Number(route.params.bookId))
const bookType = computed(() => String(route.query.type ?? 'LOCAL_TXT'))

// TXT state
const chapters = ref<TxtChapterMeta[]>([])
const currentChapterIdx = ref(0)
const chapterTitle = ref('')
const paragraphs = ref<string[]>([])

// EPUB state
const epubHost = ref<HTMLElement | null>(null)
const epubCfi = ref<string | null>(null)
const epubPct = ref(0)
const epubController = new FoliateEpubController()

const loading = ref(true)
const error = ref('')
const syncHint = ref('')

let progressTimer: ReturnType<typeof setTimeout> | null = null

function scheduleProgressSync(payload: { chapterIdx?: number; cfi?: string | null; pct?: number }) {
  if (progressTimer) clearTimeout(progressTimer)
  syncHint.value = '进度待同步...'
  progressTimer = setTimeout(async () => {
    try {
      await api.updateProgress({
        bookId: bookId.value,
        chapterIdx: payload.chapterIdx ?? currentChapterIdx.value,
        cfi: payload.cfi ?? epubCfi.value,
        pct: payload.pct ?? epubPct.value,
      })
      syncHint.value = '进度已同步'
    } catch {
      syncHint.value = '进度同步失败'
    }
  }, 3000)
}

async function loadTxtChapter(idx: number) {
  loading.value = true
  error.value = ''
  try {
    const data = await api.getTxtChapter(bookId.value, idx)
    currentChapterIdx.value = data.index
    chapterTitle.value = data.title
    // Render strictly as plain text paragraphs (never v-html)
    paragraphs.value = data.content.split(/\r?\n/).filter((line) => line.trim().length > 0)
    const pct = chapters.value.length > 0 ? ((idx + 1) / chapters.value.length) * 100 : 0
    scheduleProgressSync({ chapterIdx: idx, pct })
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加载章节失败'
  } finally {
    loading.value = false
  }
}

async function initReader() {
  loading.value = true
  error.value = ''
  try {
    if (bookType.value === 'LOCAL_EPUB') {
      const blob = await api.fetchLocalBookBlob(bookId.value)
      loading.value = false
      if (epubHost.value) {
        await epubController.mount(epubHost.value, blob, {
          onRelocate: (detail) => {
            epubCfi.value = detail.cfi ?? null
            epubPct.value = (detail.fraction ?? 0) * 100
            scheduleProgressSync({ cfi: epubCfi.value, pct: epubPct.value })
          },
        })
      }
    } else if (bookType.value === 'LOCAL_TXT') {
      chapters.value = await api.listTxtChapters(bookId.value)
      if (chapters.value.length > 0) {
        await loadTxtChapter(0)
      } else {
        loading.value = false
      }
    } else {
      chapterTitle.value = '在线书源阅读器（Phase 1 骨架）'
      paragraphs.value = ['等待接入具体 Legado 书源章节抓取结果。']
      loading.value = false
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : '打开书籍失败'
    loading.value = false
  }
}

onMounted(() => {
  void initReader()
})

onBeforeUnmount(() => {
  if (progressTimer) clearTimeout(progressTimer)
  epubController.destroy()
})
</script>

<template>
  <section class="stack">
    <div class="card row" style="justify-content: space-between">
      <div class="row">
        <label>
          主题
          <select v-model="prefs.theme">
            <option value="light">日间</option>
            <option value="sepia">护眼纸张</option>
            <option value="dark">夜间</option>
          </select>
        </label>
        <label>
          字号
          <input v-model.number="prefs.fontSize" type="number" min="14" max="30" style="width: 68px" />
        </label>
        <label>
          行距
          <input v-model.number="prefs.lineHeight" type="number" step="0.1" min="1.2" max="2.6" style="width: 72px" />
        </label>
        <label>
          模式
          <select v-model="prefs.mode">
            <option value="scroll">滚动</option>
            <option value="paged">翻页</option>
          </select>
        </label>
      </div>
      <span class="muted">{{ syncHint }}</span>
    </div>

    <p v-if="error" class="error">{{ error }}</p>

    <div
      class="reader-surface"
      :class="[`reader-theme-${prefs.theme}`, prefs.mode === 'paged' ? 'reader-paged' : '']"
      :style="{ fontSize: `${prefs.fontSize}px`, lineHeight: String(prefs.lineHeight) }"
    >
      <template v-if="bookType === 'LOCAL_EPUB'">
        <div ref="epubHost" style="width: 100%; height: 68vh" />
        <div class="row" style="justify-content: space-between; margin-top: 12px">
          <button class="btn-ghost" @click="epubController.prev()">上一页</button>
          <span class="muted">{{ epubPct.toFixed(1) }}%</span>
          <button class="btn-ghost" @click="epubController.next()">下一页</button>
        </div>
      </template>

      <template v-else>
        <p v-if="loading" class="muted">加载中...</p>
        <article v-else>
          <h2 style="margin-top: 0">{{ chapterTitle }}</h2>
          <p v-for="(para, i) in paragraphs" :key="i" style="text-indent: 2em">{{ para }}</p>
        </article>
      </template>
    </div>

    <div v-if="bookType === 'LOCAL_TXT' && chapters.length > 0" class="card row" style="justify-content: space-between">
      <button
        class="btn-ghost"
        :disabled="currentChapterIdx <= 0"
        @click="loadTxtChapter(currentChapterIdx - 1)"
      >
        上一章
      </button>
      <select
        :value="currentChapterIdx"
        @change="loadTxtChapter(Number(($event.target as HTMLSelectElement).value))"
      >
        <option v-for="ch in chapters" :key="ch.index" :value="ch.index">
          {{ ch.title }}
        </option>
      </select>
      <button
        class="btn-ghost"
        :disabled="currentChapterIdx >= chapters.length - 1"
        @click="loadTxtChapter(currentChapterIdx + 1)"
      >
        下一章
      </button>
    </div>
  </section>
</template>
