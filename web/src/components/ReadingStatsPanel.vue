<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type ReadingStatsDailyDto,
  type ReadingStatsSummaryDto,
} from '../api/client'
import StatusBanner from './StatusBanner.vue'
import { formatCharCount, formatReadingDuration } from '../utils/format'

const days = ref<7 | 30>(30)
const stats = ref<ReadingStatsSummaryDto | null>(null)
const loading = ref(true)
const error = ref('')
const unavailable = ref('')

const maxDailySeconds = computed(() => {
  const daily = stats.value?.daily ?? []
  let max = 0
  for (const item of daily) {
    if (item.durationSeconds > max) max = item.durationSeconds
  }
  return max
})

const hasAnyReadingData = computed(() => {
  if (!stats.value) return false
  return (
    stats.value.totalSeconds > 0 ||
    stats.value.totalChapters > 0 ||
    stats.value.daily.some((d) => d.durationSeconds > 0)
  )
})

function barHeightPct(item: ReadingStatsDailyDto): string {
  const max = maxDailySeconds.value
  if (max <= 0 || item.durationSeconds <= 0) return '2px'
  const pct = Math.max(4, Math.round((item.durationSeconds / max) * 100))
  return `${pct}%`
}

function shortDate(dateStr: string): string {
  const parts = dateStr.split('-')
  if (parts.length === 3) {
    return `${parts[1]}-${parts[2]}`
  }
  return dateStr.slice(-5)
}

function shouldShowLabel(index: number, total: number): boolean {
  if (days.value === 7 || total <= 10) return true
  if (index === 0 || index === total - 1) return true
  return index % 5 === 0
}

function isMidChartLabel(index: number, total: number): boolean {
  if (days.value === 7 || total <= 10) return false
  return index !== 0 && index !== total - 1 && index !== Math.floor((total - 1) / 2) && index % 5 === 0
}

function formatDayTooltip(item: ReadingStatsDailyDto): string {
  return `${item.date} · ${formatReadingDuration(item.durationSeconds)} · ${item.chaptersRead} 章 · ${formatCharCount(item.charsRead)}`
}

async function loadStats() {
  loading.value = true
  error.value = ''
  unavailable.value = ''
  try {
    stats.value = await api.getReadingStats(days.value)
  } catch (e) {
    stats.value = null
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      unavailable.value = '后端尚未启用阅读统计接口（GET /api/stats/reading），待 app-api 联调后自动展示。'
    } else {
      error.value = e instanceof Error ? e.message : '加载阅读统计失败'
    }
  } finally {
    loading.value = false
  }
}

function switchRange(nextDays: 7 | 30) {
  if (days.value === nextDays && !error.value) return
  days.value = nextDays
  void loadStats()
}

onMounted(() => {
  void loadStats()
})
</script>

<template>
  <div class="card stack">
    <div class="row" style="justify-content: space-between">
      <div>
        <h2 style="margin: 0; font-size: 1.05rem">阅读统计</h2>
        <span class="muted" style="font-size: 0.8rem">仅统计前台可见阅读时长，自动去重合并</span>
      </div>
      <div class="row" style="gap: 8px">
        <div class="segmented segmented-compact" role="tablist" aria-label="统计时间范围">
          <button
            type="button"
            role="tab"
            :aria-selected="days === 7"
            :class="{ active: days === 7 }"
            @click="switchRange(7)"
          >
            近 7 天
          </button>
          <button
            type="button"
            role="tab"
            :aria-selected="days === 30"
            :class="{ active: days === 30 }"
            @click="switchRange(30)"
          >
            近 30 天
          </button>
        </div>
        <button type="button" class="btn-ghost btn-xs" :disabled="loading" @click="loadStats">
          刷新
        </button>
      </div>
    </div>

    <StatusBanner v-if="unavailable" kind="warning" :message="unavailable" />
    <StatusBanner v-if="error" kind="error" :message="error" dismissible @dismiss="error = ''" />

    <div v-if="loading" class="stack">
      <div class="skeleton-line" style="height: 64px" />
      <div class="skeleton-line" style="height: 110px" />
    </div>

    <template v-else-if="stats">
      <div class="stats-grid">
        <div class="state-chip">
          <span class="muted" style="font-size: 0.78rem">总阅读时长</span>
          <strong class="reading-kpi">{{ formatReadingDuration(stats.totalSeconds) }}</strong>
          <span class="muted" style="font-size: 0.76rem">
            累计阅读 {{ formatCharCount(stats.totalChars) }}
          </span>
        </div>
        <div class="state-chip">
          <span class="muted" style="font-size: 0.78rem">连续阅读</span>
          <strong class="reading-kpi">{{ stats.streakDays }} 天</strong>
          <span class="muted" style="font-size: 0.76rem">保持每日阅读节奏</span>
        </div>
        <div class="state-chip">
          <span class="muted" style="font-size: 0.78rem">已读章节</span>
          <strong class="reading-kpi">{{ stats.totalChapters }} 章</strong>
          <span class="muted" style="font-size: 0.76rem">近 {{ days }} 天统计</span>
        </div>
        <div class="state-chip">
          <span class="muted" style="font-size: 0.78rem">活跃书籍</span>
          <strong class="reading-kpi">{{ stats.activeBooks }} 本</strong>
          <span class="muted" style="font-size: 0.76rem">产生阅读记录的书籍</span>
        </div>
      </div>

      <div v-if="!hasAnyReadingData" class="empty-inline muted">
        近 {{ days }} 天暂无阅读记录，打开任意书籍开始阅读后将自动统计。
      </div>

      <!-- Pure CSS flex bar chart -->
      <div v-if="stats.daily.length > 0" class="stack" style="gap: 8px">
        <div class="row" style="justify-content: space-between">
          <span style="font-size: 0.86rem; font-weight: 600">每日阅读时长</span>
          <span v-if="maxDailySeconds > 0" class="muted" style="font-size: 0.76rem">
            峰值：{{ formatReadingDuration(maxDailySeconds) }}
          </span>
        </div>
        <div class="stats-chart" role="img" :aria-label="`近 ${days} 天每日阅读时长柱状图`">
          <div
            v-for="(item, idx) in stats.daily"
            :key="item.date"
            class="stats-bar-col"
            :title="formatDayTooltip(item)"
          >
            <div class="stats-bar-track">
              <div
                class="stats-bar-fill"
                :class="{ 'stats-bar-empty': item.durationSeconds <= 0 }"
                :style="{ height: barHeightPct(item) }"
              />
            </div>
            <span class="stats-bar-label" :class="{ 'stats-bar-label-mid': isMidChartLabel(idx, stats.daily.length) }">
              {{ shouldShowLabel(idx, stats.daily.length) ? shortDate(item.date) : '' }}
            </span>
          </div>
        </div>
      </div>

      <!-- Top books -->
      <div v-if="stats.topBooks.length > 0" class="stack" style="gap: 6px">
        <span style="font-size: 0.86rem; font-weight: 600">阅读最多的书籍</span>
        <div class="invite-list">
          <div v-for="(book, idx) in stats.topBooks" :key="book.bookId" class="invite-row">
            <div class="row" style="gap: 10px; min-width: 0; flex: 1">
              <span class="stats-rank">{{ idx + 1 }}</span>
              <div class="stack" style="gap: 2px; min-width: 0">
                <RouterLink :to="`/read/${book.bookId}`" class="shelf-book-title ellipsis">
                  {{ book.title }}
                </RouterLink>
                <span class="muted ellipsis" style="font-size: 0.78rem">
                  {{ book.author || '未知作者' }}
                </span>
              </div>
            </div>
            <div class="stack" style="gap: 2px; align-items: flex-end; flex-shrink: 0">
              <strong style="font-size: 0.86rem">{{ formatReadingDuration(book.durationSeconds) }}</strong>
              <span class="muted" style="font-size: 0.76rem">{{ book.chaptersRead }} 章</span>
            </div>
          </div>
        </div>
      </div>
    </template>
  </div>
</template>
