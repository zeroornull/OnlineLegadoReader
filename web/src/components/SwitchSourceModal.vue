<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type BookshelfItemDto,
  type SwitchCandidateDto,
} from '../api/client'
import { useScrollLock } from '../composables/useScrollLock'
import StatusBanner from './StatusBanner.vue'

const props = defineProps<{
  open: boolean
  bookId: number
  bookTitle: string
  currentSourceId?: number | null
}>()

const emit = defineEmits<{
  close: []
  switched: [item: BookshelfItemDto, candidate: SwitchCandidateDto]
}>()

const loading = ref(false)
useScrollLock(computed(() => props.open))
const switchingKey = ref<string | null>(null)
const error = ref('')
const notice = ref('')
const keyword = ref('')
const candidates = ref<SwitchCandidateDto[]>([])

function candidateKey(c: SwitchCandidateDto): string {
  return `${c.sourceId}:${c.bookUrl}`
}

function healthColor(score: number): string {
  if (score >= 80) return '#16a34a'
  if (score >= 50) return '#d97706'
  return '#dc2626'
}

async function loadCandidates() {
  if (!props.bookId) return
  loading.value = true
  error.value = ''
  notice.value = ''
  candidates.value = []
  try {
    candidates.value = await api.getSwitchCandidates(
      props.bookId,
      keyword.value.trim() || undefined,
    )
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      notice.value = '后端尚未启用一键换源接口（POST /api/books/{id}/switch-candidates）。'
    } else {
      error.value = e instanceof Error ? e.message : '加载换源候选失败'
    }
  } finally {
    loading.value = false
  }
}

async function applySwitch(candidate: SwitchCandidateDto) {
  const key = candidateKey(candidate)
  switchingKey.value = key
  error.value = ''
  notice.value = ''
  try {
    const switchedItem = await api.switchBookSource(props.bookId, {
      sourceId: candidate.sourceId,
      bookUrl: candidate.bookUrl,
      sourceName: candidate.sourceName,
      latestChapter: candidate.latestChapter,
      coverUrl: candidate.coverUrl,
    })
    if (!switchedItem || !Number.isFinite(switchedItem.bookId) || switchedItem.bookId <= 0) {
      error.value = '换源响应缺少有效的书籍 ID，请刷新书架后重试。'
      return
    }
    emit('switched', switchedItem, candidate)
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      notice.value = '后端尚未启用换源切换接口（POST /api/books/{id}/switch-source）。'
    } else {
      error.value = e instanceof Error ? e.message : '切换书源失败'
    }
  } finally {
    switchingKey.value = null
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
    if (isOpen) {
      keyword.value = props.bookTitle || ''
      void loadCandidates()
    }
  },
)

onMounted(() => window.addEventListener('keydown', handleKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', handleKeydown))
</script>

<template>
  <Teleport to="body">
    <div v-if="open" class="modal-backdrop" @click.self="emit('close')">
      <div
        class="card modal-card modal-wide stack"
        role="dialog"
        aria-modal="true"
        aria-label="一键换源"
      >
        <div class="row" style="justify-content: space-between; flex-wrap: nowrap">
          <div style="min-width: 0">
            <h3 class="ellipsis" style="margin: 0">一键换源：《{{ bookTitle || '当前书籍' }}》</h3>
            <span class="muted" style="font-size: 0.8rem">按书源健康度与延迟排序，切换后自动刷新目录</span>
          </div>
          <button type="button" class="btn-icon" aria-label="关闭" @click="emit('close')">×</button>
        </div>

        <form class="row sources-search-form" @submit.prevent="loadCandidates">
          <input
            v-model="keyword"
            type="search"
            enterkeyhint="search"
            autocapitalize="off"
            autocorrect="off"
            autocomplete="off"
            placeholder="换源检索书名关键词..."
            class="sources-search-input"
          />
          <button type="submit" class="btn-sm" :disabled="loading" style="white-space: nowrap; flex-shrink: 0">
            {{ loading ? '搜索中...' : '重新搜源' }}
          </button>
        </form>

        <StatusBanner v-if="error" kind="error" :message="error" dismissible @dismiss="error = ''" />
        <StatusBanner v-if="notice" kind="warning" :message="notice" dismissible @dismiss="notice = ''" />

        <div v-if="loading" class="stack">
          <div class="skeleton-line" />
          <div class="skeleton-line" />
          <div class="skeleton-line" style="width: 75%" />
        </div>

        <p v-else-if="candidates.length === 0 && !error && !notice" class="muted" style="margin: 0">
          未找到可用的替代书源候选。
        </p>

        <div v-else class="candidate-list">
          <article
            v-for="cand in candidates"
            :key="candidateKey(cand)"
            class="candidate-row"
          >
            <div style="flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 4px">
              <div class="row" style="gap: 6px">
                <strong>{{ cand.sourceName }}</strong>
                <span v-if="cand.sourceScope" class="badge" :class="cand.sourceScope === 'PUBLIC' ? 'badge-public' : 'badge-private'">
                  {{ cand.sourceScope }}
                </span>
                <span v-if="currentSourceId === cand.sourceId" class="badge badge-warn">当前源</span>
                <span
                  v-if="cand.healthScore !== null && cand.healthScore !== undefined"
                  style="font-size: 0.78rem; font-weight: 600"
                  :style="{ color: healthColor(cand.healthScore) }"
                >
                  健康 {{ cand.healthScore.toFixed(0) }}
                </span>
                <span v-if="cand.latencyMs !== null && cand.latencyMs !== undefined" class="muted" style="font-size: 0.78rem">
                  {{ Math.round(cand.latencyMs) }} ms
                </span>
              </div>
              <div class="muted ellipsis" style="font-size: 0.82rem">
                {{ cand.name }}
                <template v-if="cand.author"> · {{ cand.author }}</template>
                <template v-if="cand.latestChapter"> · 最新：{{ cand.latestChapter }}</template>
                <template v-if="cand.chapterCount"> · {{ cand.chapterCount }} 章</template>
              </div>
            </div>
            <button
              type="button"
              class="btn-sm"
              :disabled="Boolean(switchingKey)"
              @click="applySwitch(cand)"
            >
              {{ switchingKey === candidateKey(cand) ? '切换中...' : '切换' }}
            </button>
          </article>
        </div>
      </div>
    </div>
  </Teleport>
</template>
