<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type BookCacheMode,
  type BookCacheStatusResponse,
  type StartBookCachePayload,
} from '../api/client'
import {
  computeCacheRangePreview,
  formatCacheProgressText,
  formatCacheSpeedEta,
  formatCooldownHint,
} from '../utils/format'
import { useScrollLock } from '../composables/useScrollLock'
import StatusBanner from './StatusBanner.vue'

const POLL_INTERVAL_MS = 1200

const props = defineProps<{
  open: boolean
  bookId: number
  bookTitle: string
  currentChapterIndex?: number
  totalChapters?: number
}>()

const emit = defineEmits<{
  close: []
  updated: [status: BookCacheStatusResponse]
}>()

const status = ref<BookCacheStatusResponse | null>(null)
useScrollLock(computed(() => props.open))
const loadingStatus = ref(false)
const actionBusy = ref(false)
const cancelling = ref(false)
const clearing = ref(false)
const unsupported = ref(false)
const error = ref('')
const feedback = ref('')

let runGen = 0
let pollTimer: ReturnType<typeof setTimeout> | null = null

const safeCurrentIdx = computed(() => {
  const raw = props.currentChapterIndex ?? 0
  return Number.isFinite(raw) ? Math.max(0, Math.trunc(raw)) : 0
})

const effectiveTotal = computed(() => {
  const fromStatus = status.value?.totalCount ?? 0
  if (Number.isFinite(fromStatus) && fromStatus > 0) return Math.trunc(fromStatus)
  const fromProp = props.totalChapters ?? 0
  return Number.isFinite(fromProp) && fromProp > 0 ? Math.trunc(fromProp) : 0
})

const cachedCount = computed(() => {
  const raw = status.value?.cachedCount ?? 0
  return Number.isFinite(raw) ? Math.max(0, Math.trunc(raw)) : 0
})

const pinnedCount = computed(() => {
  const raw = status.value?.pinnedCount ?? 0
  return Number.isFinite(raw) ? Math.max(0, Math.trunc(raw)) : 0
})

const activeJob = computed(() => status.value?.job ?? null)
const isRunning = computed(() => Boolean(activeJob.value?.running))

const progressPct = computed(() => {
  const job = activeJob.value
  if (!job || !Number.isFinite(job.total) || job.total <= 0) return 0
  const processed = Number.isFinite(job.processed) ? Math.max(0, job.processed) : 0
  return Math.max(0, Math.min(100, Math.round((Math.min(processed, job.total) / job.total) * 100)))
})

const progressText = computed(() => formatCacheProgressText(activeJob.value))
const speedEtaText = computed(() => formatCacheSpeedEta(activeJob.value))
const cooldownHint = computed(() => formatCooldownHint(activeJob.value))
const showCooldownStrip = computed(() => {
  const job = activeJob.value
  if (!job || !cooldownHint.value) return false
  const remainingMs =
    typeof job.cooldownRemainingMs === 'number' && Number.isFinite(job.cooldownRemainingMs)
      ? job.cooldownRemainingMs
      : 0
  return isRunning.value || remainingMs > 0
})

const currentConcurrency = computed(() => {
  const raw = activeJob.value?.currentConcurrency
  return typeof raw === 'number' && Number.isFinite(raw) && raw > 0 ? Math.trunc(raw) : 0
})

const failedCount = computed(() => {
  const raw = activeJob.value?.failed ?? 0
  return Number.isFinite(raw) ? Math.max(0, Math.trunc(raw)) : 0
})

const failedIndices = computed<number[]>(() => {
  const raw = activeJob.value?.failedIndices
  if (!Array.isArray(raw)) return []
  const seen = new Set<number>()
  const result: number[] = []
  for (const item of raw) {
    if (typeof item === 'number' && Number.isFinite(item) && item >= 0) {
      const idx = Math.trunc(item)
      if (!seen.has(idx)) {
        seen.add(idx)
        result.push(idx)
      }
    }
  }
  return result
})

const canRetryFailed = computed(() =>
  Boolean(activeJob.value && !isRunning.value && failedCount.value > 0 && !unsupported.value),
)

const jobBannerKind = computed<'success' | 'warning' | 'error'>(() => {
  const job = activeJob.value
  if (!job) return 'success'
  if (job.errorMessage && job.errorMessage.trim()) return 'error'
  if (job.cancelled || job.failed > 0) return 'warning'
  return 'success'
})

const presets = computed(() => {
  const defs: ReadonlyArray<{
    key: string
    title: string
    mode: BookCacheMode
    startIndex: number
    count?: number
  }> = [
    {
      key: 'after-50',
      title: '后 50 章',
      mode: 'AFTER',
      startIndex: safeCurrentIdx.value,
      count: 50,
    },
    {
      key: 'after-200',
      title: '后 200 章',
      mode: 'AFTER',
      startIndex: safeCurrentIdx.value,
      count: 200,
    },
    {
      key: 'all-uncached',
      title: '全部未缓存',
      mode: 'ALL_UNCACHED',
      startIndex: safeCurrentIdx.value,
    },
  ]

  return defs.map((def) => {
    const preview = computeCacheRangePreview({
      mode: def.mode,
      startIndex: def.startIndex,
      count: def.count,
      totalCount: effectiveTotal.value,
      cachedCount: cachedCount.value,
    })
    const emptyKnownRange = effectiveTotal.value > 0 && preview.plannedCount === 0
    return {
      ...def,
      previewLabel: preview.label,
      disabled:
        unsupported.value ||
        isRunning.value ||
        actionBusy.value ||
        clearing.value ||
        props.bookId <= 0 ||
        emptyKnownRange,
    }
  })
})

function stopPolling() {
  if (pollTimer !== null) {
    clearTimeout(pollTimer)
    pollTimer = null
  }
}

function schedulePoll(expectedGen: number) {
  stopPolling()
  if (!props.open || expectedGen !== runGen) return
  pollTimer = setTimeout(() => {
    pollTimer = null
    void fetchStatus(expectedGen, true)
  }, POLL_INTERVAL_MS)
}

function applyStatus(next: BookCacheStatusResponse) {
  status.value = next
  emit('updated', next)
}

function handleEndpointError(err: unknown, fallbackMessage: string) {
  stopPolling()
  if (isOptionalEndpointError(err) || isServiceUnavailableError(err)) {
    unsupported.value = true
    error.value = ''
    return
  }
  error.value = err instanceof Error ? err.message : fallbackMessage
}

async function fetchStatus(expectedGen = runGen, isPoll = false) {
  if (!props.open || !Number.isFinite(props.bookId) || props.bookId <= 0) return
  if (!isPoll) {
    loadingStatus.value = true
    error.value = ''
  }
  try {
    const res = await api.getBookCacheStatus(props.bookId)
    if (expectedGen !== runGen || !props.open) return
    unsupported.value = false
    applyStatus(res)
    if (res.job?.running) {
      schedulePoll(expectedGen)
    } else {
      stopPolling()
    }
  } catch (e) {
    if (expectedGen !== runGen || !props.open) return
    handleEndpointError(e, '获取离线缓存状态失败，已停止轮询')
  } finally {
    if (expectedGen === runGen) {
      loadingStatus.value = false
    }
  }
}

async function startCache(
  mode: BookCacheMode,
  startIndex: number,
  count?: number,
  chapterIndices?: number[],
) {
  if (isRunning.value || actionBusy.value || clearing.value || unsupported.value) return
  if (!Number.isFinite(props.bookId) || props.bookId <= 0) return

  const expectedGen = ++runGen
  stopPolling()
  actionBusy.value = true
  error.value = ''
  feedback.value = ''
  try {
    const payload: StartBookCachePayload = {
      startIndex,
      mode,
      ...(mode === 'AFTER' && typeof count === 'number' ? { count } : {}),
      ...(mode === 'RETRY_FAILED' && chapterIndices && chapterIndices.length > 0
        ? { chapterIndices }
        : {}),
    }
    const job = await api.startBookCache(props.bookId, payload)
    if (expectedGen !== runGen || !props.open) return
    applyStatus({
      bookId: props.bookId,
      cachedCount: status.value?.cachedCount ?? 0,
      pinnedCount: status.value?.pinnedCount ?? 0,
      totalCount: effectiveTotal.value,
      job,
    })
    if (job.running) {
      schedulePoll(expectedGen)
    } else {
      void fetchStatus(expectedGen, true)
    }
  } catch (e) {
    if (expectedGen !== runGen || !props.open) return
    handleEndpointError(e, '启动离线缓存任务失败')
  } finally {
    if (expectedGen === runGen) {
      actionBusy.value = false
    }
  }
}

function retryFailed() {
  if (!canRetryFailed.value) return
  if (failedIndices.value.length > 0) {
    void startCache('RETRY_FAILED', 0, undefined, failedIndices.value)
    return
  }
  void startCache('ALL_UNCACHED', 0)
}

async function cancelCache() {
  if (!isRunning.value || cancelling.value || unsupported.value) return
  const expectedGen = runGen
  cancelling.value = true
  error.value = ''
  feedback.value = ''
  try {
    const job = await api.cancelBookCache(props.bookId)
    if (expectedGen !== runGen || !props.open) return
    if (status.value) {
      applyStatus({
        ...status.value,
        job,
      })
    }
    if (job?.running) {
      schedulePoll(expectedGen)
    } else {
      stopPolling()
      void fetchStatus(expectedGen, true)
    }
  } catch (e) {
    if (expectedGen !== runGen || !props.open) return
    handleEndpointError(e, '取消离线缓存任务失败')
  } finally {
    if (expectedGen === runGen) {
      cancelling.value = false
    }
  }
}

async function clearCache() {
  if (isRunning.value || clearing.value || unsupported.value || pinnedCount.value <= 0) return
  const expectedGen = ++runGen
  stopPolling()
  clearing.value = true
  error.value = ''
  feedback.value = ''
  try {
    const res = await api.clearBookCache(props.bookId)
    if (expectedGen !== runGen || !props.open) return
    const count = Number.isFinite(res.unpinnedCount) ? Math.max(0, Math.trunc(res.unpinnedCount)) : 0
    feedback.value = `已清理 ${count} 章固定缓存，后续将按正常过期策略自动回收。`
    await fetchStatus(expectedGen, true)
  } catch (e) {
    if (expectedGen !== runGen || !props.open) return
    handleEndpointError(e, '清理固定缓存失败')
  } finally {
    if (expectedGen === runGen) {
      clearing.value = false
    }
  }
}

function resetAndLoad() {
  runGen += 1
  stopPolling()
  status.value = null
  loadingStatus.value = false
  actionBusy.value = false
  cancelling.value = false
  clearing.value = false
  unsupported.value = false
  error.value = ''
  feedback.value = ''
  if (props.open) {
    void fetchStatus(runGen, false)
  }
}

function requestClose() {
  emit('close')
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
      resetAndLoad()
    } else {
      runGen += 1
      stopPolling()
      actionBusy.value = false
      cancelling.value = false
      clearing.value = false
    }
  },
)

watch(
  () => props.bookId,
  () => {
    if (props.open) {
      resetAndLoad()
    }
  },
)

onMounted(() => window.addEventListener('keydown', handleKeydown))
onBeforeUnmount(() => {
  runGen += 1
  stopPolling()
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
        aria-label="离线缓存"
      >
        <div class="row" style="justify-content: space-between; align-items: flex-start; flex-wrap: nowrap">
          <div style="min-width: 0">
            <h3 class="ellipsis" style="margin: 0">离线缓存</h3>
            <p class="muted" style="margin: 4px 0 0; font-size: 0.8rem; line-height: 1.45">
              原地缓存章节到服务端并固定保留（不受 7 天自动清理），不会生成第二本书；书源失效或断网时也能继续读。
            </p>
          </div>
          <button
            type="button"
            class="btn-icon"
            aria-label="关闭"
            @click="requestClose"
          >
            ×
          </button>
        </div>

        <div class="cache-status-strip">
          <span v-if="bookTitle" class="ellipsis" style="font-size: 0.84rem; font-weight: 600; max-width: 100%">
            《{{ bookTitle }}》
          </span>
          <div class="row" style="gap: 8px">
            <span v-if="loadingStatus && !status" class="muted" style="font-size: 0.82rem">
              正在读取缓存状态...
            </span>
            <span v-else-if="!unsupported" style="font-size: 0.84rem">
              已缓存 <strong>{{ cachedCount }}</strong> / {{ effectiveTotal > 0 ? effectiveTotal : '—' }} 章
            </span>
            <span v-if="pinnedCount > 0 && !unsupported" class="badge badge-public">
              已固定 {{ pinnedCount }} 章
            </span>
          </div>
        </div>

        <StatusBanner
          v-if="unsupported"
          kind="warning"
          title="暂未启用离线缓存"
          message="后端尚未启用离线缓存接口（/api/books/{id}/cache），待服务更新后即可使用。"
        />

        <StatusBanner
          v-if="error"
          kind="error"
          :message="error"
          dismissible
          @dismiss="error = ''"
        />

        <StatusBanner
          v-if="feedback"
          kind="info"
          :message="feedback"
          dismissible
          @dismiss="feedback = ''"
        />

        <div v-if="!unsupported" class="field">
          <span class="field-label">选择缓存范围</span>
          <div class="cache-preset-grid" role="group" aria-label="缓存范围预设">
            <button
              v-for="preset in presets"
              :key="preset.key"
              type="button"
              class="cache-preset-card"
              :disabled="preset.disabled"
              @click="startCache(preset.mode, preset.startIndex, preset.count)"
            >
              <span class="cache-preset-title">{{ preset.title }}</span>
              <span class="muted" style="font-size: 0.76rem">{{ preset.previewLabel }}</span>
            </button>
          </div>
        </div>

        <div v-if="activeJob && isRunning" class="cache-progress-box stack">
          <div class="row" style="justify-content: space-between; gap: 8px">
            <span style="font-size: 0.84rem; font-weight: 600">
              {{ activeJob.cancelled ? '正在取消缓存任务...' : '正在缓存章节...' }}
            </span>
            <div class="cache-progress-meta">
              <span v-if="currentConcurrency > 0" class="badge cache-concurrency-badge">
                并发 {{ currentConcurrency }}
              </span>
              <span class="muted cache-pct">
                {{ progressPct }}%
              </span>
            </div>
          </div>
          <div
            class="progress-bar progress-bar-lg"
            role="progressbar"
            aria-label="离线缓存进度"
            :aria-valuemin="0"
            :aria-valuemax="100"
            :aria-valuenow="progressPct"
          >
            <div class="progress-fill" :style="{ width: `${progressPct}%` }" />
          </div>
          <div class="cache-metrics-row">
            <span class="muted" style="font-size: 0.8rem">{{ progressText }}</span>
            <span v-if="speedEtaText" class="cache-speed-chip">{{ speedEtaText }}</span>
          </div>
          <div class="muted" style="font-size: 0.74rem">关闭窗口不会中断服务端缓存任务</div>
        </div>

        <StatusBanner
          v-else-if="activeJob"
          :kind="jobBannerKind"
          :title="activeJob.cancelled ? '已取消' : activeJob.errorMessage ? '缓存异常' : '缓存任务结果'"
          :message="progressText"
        />

        <div v-if="showCooldownStrip" class="cache-cooldown-strip" role="status">
          {{ cooldownHint }}
        </div>

        <div class="cache-footer-row">
          <div class="cache-footer-actions">
            <button
              v-if="isRunning"
              type="button"
              class="btn-danger"
              :disabled="cancelling"
              @click="cancelCache"
            >
              {{ cancelling ? '取消中...' : '取消缓存' }}
            </button>
            <template v-else>
              <button
                v-if="canRetryFailed"
                type="button"
                :disabled="actionBusy || clearing || props.bookId <= 0"
                @click="retryFailed"
              >
                重试失败章 ({{ failedCount }})
              </button>
              <button
                v-if="pinnedCount > 0 && !unsupported"
                type="button"
                class="btn-ghost"
                style="color: var(--danger)"
                :disabled="clearing || actionBusy"
                title="取消本书章节的固定缓存标记（不会删除书架书籍或阅读进度）"
                @click="clearCache"
              >
                {{ clearing ? '清理中...' : '清理固定缓存' }}
              </button>
            </template>
          </div>
          <button type="button" class="btn-ghost" @click="requestClose">
            关闭
          </button>
        </div>
      </div>
    </div>
  </Teleport>
</template>
