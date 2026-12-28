<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type ArchiveBookResponse,
  type ArchiveFormat,
} from '../api/client'
import {
  clampExportChapters,
  EXPORT_CHAPTER_PRESETS,
  EXPORT_DEFAULT_CHAPTERS,
  EXPORT_MAX_CHAPTERS,
  formatArchiveSummary,
  formatSize,
} from '../utils/format'
import { useScrollLock } from '../composables/useScrollLock'
import StatusBanner from './StatusBanner.vue'

const props = defineProps<{
  open: boolean
  bookId: number
  bookTitle: string
}>()

const emit = defineEmits<{
  close: []
  archived: [result: ArchiveBookResponse]
}>()

const router = useRouter()

const format = ref<ArchiveFormat>('EPUB')
useScrollLock(computed(() => props.open))
const maxChapters = ref(EXPORT_DEFAULT_CHAPTERS)
const busy = ref(false)
const downloading = ref(false)
const error = ref('')
const notice = ref('')
const downloadFeedback = ref('')
const result = ref<ArchiveBookResponse | null>(null)
let runGen = 0

const formatOptions: ReadonlyArray<{ id: ArchiveFormat; title: string; desc: string }> = [
  { id: 'EPUB', title: 'EPUB', desc: '推荐，带目录与封面' },
  { id: 'TXT', title: 'TXT', desc: '纯文本，兼容性强' },
]

const limitPresets = EXPORT_CHAPTER_PRESETS

const clampedLimit = computed(() => clampExportChapters(maxChapters.value))

const summaryText = computed(() => (result.value ? formatArchiveSummary(result.value) : ''))

const summaryKind = computed<'success' | 'warning'>(() =>
  result.value && result.value.archivedChapters > 0 ? 'success' : 'warning',
)

function requestClose() {
  if (busy.value) return
  emit('close')
}

function resetState() {
  runGen += 1
  error.value = ''
  notice.value = ''
  downloadFeedback.value = ''
  result.value = null
  busy.value = false
  downloading.value = false
}

async function startArchive() {
  if (busy.value || !Number.isFinite(props.bookId) || props.bookId <= 0) return
  const currentGen = ++runGen
  const limit = clampedLimit.value
  maxChapters.value = limit
  busy.value = true
  error.value = ''
  notice.value = ''
  downloadFeedback.value = ''
  result.value = null
  try {
    const res = await api.archiveBook(props.bookId, {
      format: format.value,
      maxChapters: limit,
    })
    if (currentGen !== runGen) return
    if (!res?.localBook || !Number.isFinite(res.localBook.id) || res.localBook.id <= 0) {
      error.value = '导出响应缺少有效的本地书籍信息，请刷新书架后确认。'
      return
    }
    result.value = res
    emit('archived', res)
  } catch (e) {
    if (currentGen !== runGen) return
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      notice.value = '后端尚未启用在线书籍导出接口（POST /api/books/{id}/archive）。'
    } else {
      error.value = e instanceof Error ? e.message : '导出失败，请稍后重试'
    }
  } finally {
    if (currentGen === runGen) {
      busy.value = false
    }
  }
}

function openLocalBook() {
  const localBook = result.value?.localBook
  if (!localBook) return
  emit('close')
  void router.push({
    name: 'reader',
    params: { bookId: String(localBook.id) },
    query: { type: localBook.type, title: localBook.name },
  })
}

async function downloadArchivedFile() {
  const localBook = result.value?.localBook
  if (!localBook || downloading.value) return
  downloading.value = true
  error.value = ''
  downloadFeedback.value = ''
  try {
    const filename = await api.downloadLocalBookBlob(localBook.id, {
      title: localBook.name,
      type: localBook.type,
    })
    downloadFeedback.value = `已开始下载：${filename}`
  } catch (e) {
    error.value = e instanceof Error ? e.message : '下载导出文件失败'
  } finally {
    downloading.value = false
  }
}

function handleKeydown(ev: KeyboardEvent) {
  if (!props.open || ev.key !== 'Escape') return
  ev.preventDefault()
  ev.stopPropagation()
  requestClose()
}

watch(
  () => props.open,
  (isOpen) => {
    if (isOpen) {
      resetState()
    } else {
      runGen += 1
      busy.value = false
      downloading.value = false
    }
  },
)

onMounted(() => window.addEventListener('keydown', handleKeydown))
onBeforeUnmount(() => {
  runGen += 1
  window.removeEventListener('keydown', handleKeydown)
})
</script>

<template>
  <Teleport to="body">
    <div v-if="open" class="modal-backdrop" @click.self="requestClose">
      <div
        class="card modal-card modal-wide stack"
        role="dialog"
        aria-modal="true"
        aria-label="导出为本地 EPUB / TXT"
      >
        <div class="row" style="justify-content: space-between; align-items: flex-start; flex-wrap: nowrap">
          <div style="min-width: 0">
            <h3 class="ellipsis" style="margin: 0">导出为本地 EPUB / TXT</h3>
            <p class="muted" style="margin: 4px 0 0; font-size: 0.8rem; line-height: 1.45">
              《{{ bookTitle || '在线书籍' }}》 · 将在线章节打包为本地 EPUB / TXT 副本加入书架，并可下载保存到设备（Kindle / 电脑等）。若只是想断网继续看，请使用「缓存」。
            </p>
          </div>
          <button
            type="button"
            class="btn-icon"
            aria-label="关闭"
            :disabled="busy"
            @click="requestClose"
          >
            ×
          </button>
        </div>

        <form class="stack" @submit.prevent="startArchive">
          <div class="field">
            <span class="field-label">导出格式</span>
            <div class="archive-format-grid" role="radiogroup" aria-label="导出格式">
              <button
                v-for="opt in formatOptions"
                :key="opt.id"
                type="button"
                role="radio"
                class="archive-format-card"
                :class="{ active: format === opt.id }"
                :aria-checked="format === opt.id"
                :disabled="busy"
                @click="format = opt.id"
              >
                <span class="archive-format-title">{{ opt.title }}</span>
                <span class="muted" style="font-size: 0.78rem">{{ opt.desc }}</span>
              </button>
            </div>
          </div>

          <div class="field">
            <span class="field-label">章节上限（1 - {{ EXPORT_MAX_CHAPTERS }}）</span>
            <div class="pill-group" role="group" aria-label="章节数量预设">
              <button
                v-for="preset in limitPresets"
                :key="preset.value"
                type="button"
                class="pill"
                :class="{ active: clampedLimit === preset.value }"
                :disabled="busy"
                @click="maxChapters = preset.value"
              >
                {{ preset.label }}
              </button>
            </div>
            <div class="row" style="gap: 8px">
              <label class="field-inline">
                <span class="muted">自定义章数</span>
                <input
                  v-model.number="maxChapters"
                  type="number"
                  inputmode="numeric"
                  min="1"
                  :max="EXPORT_MAX_CHAPTERS"
                  step="1"
                  :disabled="busy"
                  style="width: 110px"
                  aria-label="自定义导出章节上限"
                />
              </label>
              <span class="muted" style="font-size: 0.78rem">
                默认 {{ EXPORT_DEFAULT_CHAPTERS }} 章，单次导出上限 {{ EXPORT_MAX_CHAPTERS }} 章
              </span>
            </div>
          </div>

          <StatusBanner
            v-if="busy"
            kind="info"
            title="正在导出中"
            message="服务器正在逐章抓取并打包文件，可能需要数十秒，请耐心等待且不要关闭此窗口。"
          />
          <StatusBanner v-if="error" kind="error" :message="error" dismissible @dismiss="error = ''" />
          <StatusBanner v-if="notice" kind="warning" :message="notice" dismissible @dismiss="notice = ''" />

          <div v-if="result" class="stack" style="gap: 10px">
            <StatusBanner
              :kind="summaryKind"
              title="导出完成"
              :message="summaryText"
            />
            <div class="archive-result-meta">
              <div class="row" style="gap: 8px; min-width: 0">
                <span class="badge" :class="result.format === 'EPUB' ? 'badge-public' : 'badge-ok'">
                  {{ result.format }}
                </span>
                <strong class="ellipsis" style="font-size: 0.9rem">{{ result.localBook.name }}</strong>
                <span class="muted" style="font-size: 0.8rem">{{ formatSize(result.localBook.fileSize) }}</span>
              </div>
              <div class="row" style="gap: 8px">
                <button type="button" class="btn-sm" @click="openLocalBook">
                  打开本地书
                </button>
                <button
                  type="button"
                  class="btn-ghost btn-sm"
                  :disabled="downloading"
                  @click="downloadArchivedFile"
                >
                  {{ downloading ? '下载中...' : '下载文件' }}
                </button>
              </div>
            </div>
            <StatusBanner
              v-if="downloadFeedback"
              kind="info"
              :message="downloadFeedback"
              dismissible
              @dismiss="downloadFeedback = ''"
            />
          </div>

          <div class="row" style="justify-content: flex-end; padding-top: 4px">
            <button type="button" class="btn-ghost" :disabled="busy" @click="requestClose">
              {{ result ? '关闭' : '取消' }}
            </button>
            <button type="submit" :disabled="busy || bookId <= 0">
              {{ busy ? '抓取并打包中...' : result ? '再次导出' : '开始导出' }}
            </button>
          </div>
        </form>
      </div>
    </div>
  </Teleport>
</template>
