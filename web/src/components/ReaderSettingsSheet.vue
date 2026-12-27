<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { chapterCache, type CacheStats } from '../services/chapterCache'
import {
  READER_THEMES,
  useReaderPrefsStore,
  type ReaderFontFamily,
} from '../stores/readerPrefs'
import { formatSize } from '../utils/format'

const props = defineProps<{
  open: boolean
  isEpub?: boolean
}>()

const emit = defineEmits<{
  close: []
}>()

const prefs = useReaderPrefsStore()
const cacheStats = ref<CacheStats | null>(null)
const clearing = ref(false)

const fontOptions: ReadonlyArray<{ id: ReaderFontFamily; label: string }> = [
  { id: 'serif', label: '衬线' },
  { id: 'sans', label: '无衬线' },
  { id: 'mono', label: '等宽' },
]

async function refreshStats() {
  cacheStats.value = await chapterCache.stats()
}

async function clearCache() {
  clearing.value = true
  try {
    await chapterCache.clear()
    await refreshStats()
  } finally {
    clearing.value = false
  }
}

function handleKeydown(ev: KeyboardEvent) {
  if (props.open && ev.key === 'Escape') {
    ev.stopPropagation()
    emit('close')
  }
}

watch(
  () => props.open,
  (isOpen) => {
    if (isOpen) void refreshStats()
  },
)

onMounted(() => window.addEventListener('keydown', handleKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', handleKeydown))
</script>

<template>
  <Teleport to="body">
    <Transition name="sheet-fade">
      <div v-if="open" class="sheet-backdrop" @click.self="emit('close')">
        <section
          class="settings-sheet"
          :class="{ 'settings-sheet-dark': prefs.themeSpec.isDark }"
          role="dialog"
          aria-modal="true"
          aria-label="阅读排版设置"
        >
          <div class="sheet-header">
            <h3 style="margin: 0; font-size: 1rem">阅读设置</h3>
            <div class="row" style="gap: 8px">
              <button type="button" class="btn-ghost btn-sm" @click="prefs.resetDefaults()">恢复默认</button>
              <button type="button" class="btn-icon" aria-label="关闭设置" @click="emit('close')">×</button>
            </div>
          </div>

          <div class="sheet-body stack">
            <!-- Theme swatches -->
            <div class="setting-row">
              <span class="setting-label">主题</span>
              <div class="theme-swatches">
                <button
                  v-for="t in READER_THEMES"
                  :key="t.id"
                  type="button"
                  class="theme-swatch"
                  :class="{ active: prefs.theme === t.id }"
                  :style="{ background: t.bg, color: t.fg, borderColor: prefs.theme === t.id ? t.accent : t.border }"
                  @click="prefs.theme = t.id"
                >
                  {{ t.label }}
                </button>
              </div>
            </div>

            <!-- Mode -->
            <div class="setting-row">
              <span class="setting-label">翻页模式</span>
              <div class="segmented">
                <button
                  type="button"
                  :class="{ active: prefs.mode === 'scroll' }"
                  @click="prefs.mode = 'scroll'"
                >
                  上下滚动
                </button>
                <button
                  type="button"
                  :class="{ active: prefs.mode === 'paged' }"
                  @click="prefs.mode = 'paged'"
                >
                  左右翻页
                </button>
              </div>
            </div>

            <!-- Font family -->
            <div class="setting-row">
              <span class="setting-label">字体</span>
              <div class="segmented">
                <button
                  v-for="opt in fontOptions"
                  :key="opt.id"
                  type="button"
                  :class="{ active: prefs.fontFamily === opt.id }"
                  @click="prefs.fontFamily = opt.id"
                >
                  {{ opt.label }}
                </button>
              </div>
            </div>

            <!-- Font size -->
            <div class="setting-row">
              <span class="setting-label">字号（{{ prefs.fontSize }}px）</span>
              <div class="stepper">
                <button type="button" class="btn-ghost btn-sm" @click="prefs.fontSize = Math.max(13, prefs.fontSize - 1)">A-</button>
                <input
                  v-model.number="prefs.fontSize"
                  type="range"
                  min="13"
                  max="32"
                  step="1"
                  aria-label="字号"
                />
                <button type="button" class="btn-ghost btn-sm" @click="prefs.fontSize = Math.min(32, prefs.fontSize + 1)">A+</button>
              </div>
            </div>

            <!-- Line height -->
            <div class="setting-row">
              <span class="setting-label">行高（{{ prefs.lineHeight.toFixed(2) }}）</span>
              <input
                v-model.number="prefs.lineHeight"
                type="range"
                min="1.3"
                max="2.6"
                step="0.05"
                aria-label="行高"
              />
            </div>

            <!-- Paragraph spacing -->
            <div class="setting-row">
              <span class="setting-label">段间距（{{ prefs.paragraphSpacing.toFixed(1) }}em）</span>
              <input
                v-model.number="prefs.paragraphSpacing"
                type="range"
                min="0.2"
                max="2.2"
                step="0.1"
                aria-label="段间距"
              />
            </div>

            <!-- Page width (text reader) -->
            <div v-if="!isEpub" class="setting-row">
              <span class="setting-label">版心宽度（{{ prefs.pageWidth }}px）</span>
              <input
                v-model.number="prefs.pageWidth"
                type="range"
                min="560"
                max="1120"
                step="20"
                aria-label="版心宽度"
              />
            </div>

            <!-- Toggles -->
            <div class="row" style="justify-content: space-between; gap: 16px">
              <label v-if="!isEpub" class="check-label">
                <input v-model="prefs.textIndent" type="checkbox" />
                <span>首行缩进两字符</span>
              </label>
              <label class="check-label">
                <input v-model="prefs.autoHideToolbar" type="checkbox" />
                <span>阅读时自动隐藏工具栏</span>
              </label>
            </div>

            <!-- Silent fallback toggle -->
            <label v-if="!isEpub" class="switch-row">
              <div class="switch-text">
                <span class="setting-label" style="min-width: 0; font-weight: 500">缺章自动补源</span>
                <span class="switch-hint">主书源缺章或报错时自动尝试备用书源，关闭后仅请求当前书源</span>
              </div>
              <span class="switch-control">
                <input
                  v-model="prefs.silentFallback"
                  type="checkbox"
                  role="switch"
                  class="switch-input"
                  aria-label="缺章自动补源"
                />
                <span class="switch-track" aria-hidden="true">
                  <span class="switch-thumb" />
                </span>
              </span>
            </label>

            <!-- Offline cache info -->
            <div v-if="!isEpub && cacheStats" class="cache-row">
              <span class="muted" style="font-size: 0.82rem">
                本地章节缓存：{{ cacheStats.entryCount }} 章 · {{ formatSize(cacheStats.estimatedBytes) }}
                （{{ cacheStats.backend === 'indexeddb' ? 'IndexedDB' : '内存' }}）
              </span>
              <button
                type="button"
                class="btn-ghost btn-sm"
                :disabled="clearing || cacheStats.entryCount === 0"
                @click="clearCache"
              >
                {{ clearing ? '清理中...' : '清理缓存' }}
              </button>
            </div>
          </div>
        </section>
      </div>
    </Transition>
  </Teleport>
</template>
