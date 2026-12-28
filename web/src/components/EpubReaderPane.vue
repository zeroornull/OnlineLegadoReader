<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api/client'
import {
  FoliateEpubController,
  type EpubLoadMode,
  type FlattenedTocEntry,
  type FoliateRelocateDetail,
} from '../reader/foliateAdapter'
import { useReaderPrefsStore } from '../stores/readerPrefs'
import { computeEpubMargin } from '../utils/mobile'
import StatusBanner from './StatusBanner.vue'

const props = defineProps<{
  bookId: number
  initialCfi?: string | null
}>()

const emit = defineEmits<{
  relocate: [detail: FoliateRelocateDetail]
  tocLoaded: [toc: FlattenedTocEntry[]]
  toggleChrome: []
  keydown: [ev: KeyboardEvent]
}>()

const prefs = useReaderPrefsStore()
const hostRef = ref<HTMLElement | null>(null)
const controller = new FoliateEpubController()

const loading = ref(true)
const error = ref('')
const loadMode = ref<EpubLoadMode | null>(null)
const currentLabel = ref('')
const pct = ref(0)

function buildStyle() {
  return {
    theme: prefs.themeSpec,
    fontFamily: prefs.fontFamily,
    fontFamilyCss: prefs.fontFamilyCss,
    customFontVersion: prefs.customFontVersion,
    fontSize: prefs.fontSize,
    lineHeight: prefs.lineHeight,
    paragraphSpacing: prefs.paragraphSpacing,
    mode: prefs.mode,
  }
}

async function mountBook() {
  if (!hostRef.value) return
  loading.value = true
  error.value = ''
  loadMode.value = null
  try {
    const url = api.localBookFileUrl(props.bookId)
    await controller.mountFromUrl(hostRef.value, url, {
      initialCfi: props.initialCfi,
      style: buildStyle(),
      onMode: (mode) => {
        loadMode.value = mode
      },
      onTocLoaded: (toc) => {
        emit('tocLoaded', toc)
      },
      onRelocate: (detail) => {
        pct.value = (detail.fraction ?? 0) * 100
        currentLabel.value = detail.tocItem?.label?.trim() ?? ''
        emit('relocate', detail)
      },
      onKeydown: (ev) => {
        emit('keydown', ev)
      },
    })
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') return
    error.value = e instanceof Error ? e.message : '加载 EPUB 电子书失败'
  } finally {
    loading.value = false
  }
}

watch(
  () => [
    prefs.theme,
    prefs.fontFamily,
    prefs.customFontVersion,
    prefs.fontSize,
    prefs.lineHeight,
    prefs.paragraphSpacing,
    prefs.mode,
  ],
  () => {
    controller.applyStyles(buildStyle())
  },
)

watch(
  () => props.bookId,
  () => {
    void mountBook()
  },
)

let lastEpubMargin = typeof window !== 'undefined' ? computeEpubMargin(window.innerWidth) : 44

function handleResize() {
  if (typeof window === 'undefined') return
  const nextMargin = computeEpubMargin(window.innerWidth)
  if (nextMargin !== lastEpubMargin) {
    lastEpubMargin = nextMargin
    controller.applyStyles(buildStyle())
  }
}

onMounted(() => {
  window.addEventListener('resize', handleResize, { passive: true })
  void mountBook()
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize)
  controller.destroy()
})

defineExpose({
  next: () => controller.next(),
  prev: () => controller.prev(),
  nextSection: () => controller.nextSection(),
  prevSection: () => controller.prevSection(),
  goTo: (target: string | number) => controller.goTo(target),
  goToFraction: (fraction: number) => controller.goToFraction(fraction),
})
</script>

<template>
  <div class="epub-pane">
    <StatusBanner
      v-if="error"
      kind="error"
      title="EPUB 打开失败"
      :message="error"
      style="margin: 16px"
    />
    <div v-if="error" class="row" style="justify-content: center; margin-bottom: 16px">
      <button type="button" @click="mountBook">重试加载</button>
    </div>

    <div v-if="loading" class="epub-skeleton">
      <div class="skeleton-line" style="width: 45%; height: 22px" />
      <div class="skeleton-line" />
      <div class="skeleton-line" />
      <div class="skeleton-line" style="width: 82%" />
      <div class="skeleton-line" />
      <div class="skeleton-line" style="width: 70%" />
      <span class="muted" style="font-size: 0.85rem; margin-top: 8px">正在解析 EPUB 目录与排版...</span>
    </div>

    <div
      ref="hostRef"
      class="epub-host"
      :class="{ 'epub-host-hidden': loading || Boolean(error) }"
    />

    <!-- Subtle edge tap overlays for quick page/chrome access without blocking iframe selection -->
    <button
      v-if="!loading && !error && prefs.mode === 'paged'"
      type="button"
      class="epub-edge-zone epub-edge-left"
      aria-label="上一页"
      @click="controller.prev()"
    />
    <button
      v-if="!loading && !error && prefs.mode === 'paged'"
      type="button"
      class="epub-edge-zone epub-edge-right"
      aria-label="下一页"
      @click="controller.next()"
    />

    <div v-if="!loading && !error" class="epub-statusbar">
      <div class="row epub-statusbar-nav" style="gap: 4px; flex-wrap: nowrap">
        <button type="button" class="btn-ghost btn-xs epub-nav-btn" aria-label="上一节" @click="controller.prevSection()">
          <span class="epub-label-full">上一节</span>
          <span class="epub-label-compact" aria-hidden="true">«</span>
        </button>
        <button type="button" class="btn-ghost btn-xs epub-nav-btn" aria-label="上一页" @click="controller.prev()">
          <span class="epub-label-full">上一页</span>
          <span class="epub-label-compact" aria-hidden="true">‹</span>
        </button>
      </div>
      <button
        type="button"
        class="epub-center-label"
        title="点击显隐工具栏"
        @click="emit('toggleChrome')"
      >
        <span class="ellipsis">{{ currentLabel || 'EPUB 阅读' }}</span>
        <span class="muted" style="white-space: nowrap">
          {{ pct.toFixed(1) }}%
          <template v-if="loadMode"> · {{ loadMode === 'range' ? 'Range 流式' : '完整加载' }}</template>
        </span>
      </button>
      <div class="row epub-statusbar-nav" style="gap: 4px; flex-wrap: nowrap">
        <button type="button" class="btn-ghost btn-xs epub-nav-btn" aria-label="下一页" @click="controller.next()">
          <span class="epub-label-full">下一页</span>
          <span class="epub-label-compact" aria-hidden="true">›</span>
        </button>
        <button type="button" class="btn-ghost btn-xs epub-nav-btn" aria-label="下一节" @click="controller.nextSection()">
          <span class="epub-label-full">下一节</span>
          <span class="epub-label-compact" aria-hidden="true">»</span>
        </button>
      </div>
    </div>
  </div>
</template>
