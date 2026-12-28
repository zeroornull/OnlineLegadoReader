<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type BookSourceDto,
  type SourceDebugResponse,
  type SourceDebugStage,
} from '../api/client'
import { clampDebugPage, formatSize } from '../utils/format'
import { useScrollLock } from '../composables/useScrollLock'
import StatusBanner from './StatusBanner.vue'

const props = defineProps<{
  source: BookSourceDto | null
}>()

const emit = defineEmits<{
  close: []
}>()

const stages: ReadonlyArray<{ id: SourceDebugStage; label: string }> = [
  { id: 'FULL', label: 'FULL 全流程' },
  { id: 'SEARCH', label: 'SEARCH 搜索' },
  { id: 'EXPLORE', label: 'EXPLORE 发现' },
  { id: 'BOOK_INFO', label: 'BOOK_INFO 详情' },
  { id: 'TOC', label: 'TOC 目录' },
  { id: 'CONTENT', label: 'CONTENT 正文' },
]

const stage = ref<SourceDebugStage>('FULL')
useScrollLock(computed(() => Boolean(props.source)))
const keyword = ref('')
const url = ref('')
const page = ref(1)
const running = ref(false)
const error = ref('')
const notice = ref('')
const result = ref<SourceDebugResponse | null>(null)

const needsKeyword = computed(() => stage.value === 'FULL' || stage.value === 'SEARCH')
const needsUrl = computed(() => stage.value !== 'FULL' && stage.value !== 'SEARCH')
const supportsPage = computed(
  () => stage.value === 'FULL' || stage.value === 'SEARCH' || stage.value === 'EXPLORE',
)

async function runDebug() {
  if (!props.source || running.value) return
  error.value = ''
  notice.value = ''
  result.value = null
  running.value = true
  try {
    const trimmedKeyword = needsKeyword.value ? keyword.value.trim() : ''
    const trimmedUrl = needsUrl.value ? url.value.trim() : ''
    const normalizedPage = supportsPage.value ? clampDebugPage(page.value) : undefined
    if (normalizedPage !== undefined) page.value = normalizedPage
    result.value = await api.debugSource(props.source.id, {
      stage: stage.value,
      keyword: trimmedKeyword || undefined,
      url: trimmedUrl || undefined,
      page: normalizedPage,
    })
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      notice.value = '后端尚未启用书源调试器接口（POST /api/sources/{id}/debug）。'
    } else {
      error.value = e instanceof Error ? e.message : '调试执行失败'
    }
  } finally {
    running.value = false
  }
}

function handleKeydown(ev: KeyboardEvent) {
  if (props.source && ev.key === 'Escape') {
    ev.stopPropagation()
    emit('close')
  }
}

watch(
  () => props.source?.id,
  () => {
    error.value = ''
    notice.value = ''
    result.value = null
    keyword.value = ''
    url.value = ''
    page.value = 1
    stage.value = 'FULL'
  },
)

onMounted(() => window.addEventListener('keydown', handleKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', handleKeydown))
</script>

<template>
  <Teleport to="body">
    <div v-if="source" class="modal-backdrop" @click.self="emit('close')">
      <div
        class="card modal-card modal-xl stack"
        role="dialog"
        aria-modal="true"
        aria-label="书源调试器"
      >
        <div class="row" style="justify-content: space-between; flex-wrap: nowrap">
          <div style="min-width: 0">
            <h3 class="ellipsis" style="margin: 0">书源调试器：{{ source.name }}</h3>
            <span class="muted ellipsis" style="font-size: 0.8rem; display: block">
              {{ source.scope }} · {{ source.sourceUrl }}
            </span>
          </div>
          <button type="button" class="btn-icon" aria-label="关闭" @click="emit('close')">×</button>
        </div>

        <form class="stack" @submit.prevent="runDebug">
          <div class="row">
            <label class="field-inline">
              <span>阶段</span>
              <select v-model="stage" aria-label="调试阶段">
                <option v-for="opt in stages" :key="opt.id" :value="opt.id">
                  {{ opt.label }}
                </option>
              </select>
            </label>
            <input
              v-if="needsKeyword"
              v-model="keyword"
              type="search"
              enterkeyhint="search"
              autocapitalize="off"
              autocorrect="off"
              placeholder="搜索关键词（如：凡人）"
              class="debug-flex-input"
            />
            <input
              v-if="needsUrl"
              v-model="url"
              type="url"
              inputmode="url"
              autocapitalize="off"
              autocorrect="off"
              spellcheck="false"
              placeholder="目标 URL（发现/详情/目录/正文）"
              class="debug-flex-input"
            />
            <label v-if="supportsPage" class="field-inline">
              <span>页码</span>
              <input
                v-model.number="page"
                type="number"
                inputmode="numeric"
                min="1"
                max="50"
                step="1"
                aria-label="调试页码"
                style="width: 72px"
              />
            </label>
            <button type="submit" :disabled="running">
              {{ running ? '调试中...' : '开始调试' }}
            </button>
          </div>
        </form>

        <StatusBanner v-if="error" kind="error" :message="error" dismissible @dismiss="error = ''" />
        <StatusBanner v-if="notice" kind="warning" :message="notice" dismissible @dismiss="notice = ''" />

        <div v-if="result" class="stack">
          <StatusBanner
            :kind="result.ok ? 'success' : 'warning'"
            :title="result.ok ? '调试通过' : '调试存在失败步骤'"
            :message="`${result.sourceName} · 共 ${result.steps.length} 个步骤${typeof result.totalBytes === 'number' ? ` · ${formatSize(result.totalBytes)}` : ''}`"
          />

          <div
            v-if="result.truncated || typeof result.totalBytes === 'number' || result.extractedSummary"
            class="stack"
            style="gap: 6px"
          >
            <div class="row" style="gap: 8px; font-size: 0.8rem">
              <span v-if="result.truncated" class="badge badge-warn">输出已截断</span>
              <span v-if="typeof result.totalBytes === 'number'" class="muted">
                总大小：{{ formatSize(result.totalBytes) }}<template v-if="result.totalBytes >= 1024">（{{ result.totalBytes }} B）</template>
              </span>
            </div>
            <div v-if="result.extractedSummary" class="stack" style="gap: 4px">
              <span class="muted" style="font-size: 0.76rem">提取摘要</span>
              <pre class="debug-pre">{{ result.extractedSummary }}</pre>
            </div>
          </div>

          <p v-if="result.steps.length === 0" class="muted" style="margin: 0">
            未返回步骤详情。
          </p>

          <div v-else class="debug-timeline">
            <article
              v-for="(step, idx) in result.steps"
              :key="`${step.stage}-${idx}`"
              class="debug-step-card"
              :class="step.ok ? 'debug-step-ok' : 'debug-step-fail'"
            >
              <div class="row" style="justify-content: space-between; gap: 8px">
                <div class="row" style="gap: 8px">
                  <span class="badge" :class="step.ok ? 'badge-public' : 'badge-danger'">
                    {{ step.ok ? 'OK' : 'FAIL' }}
                  </span>
                  <span class="badge">{{ step.stage }}</span>
                  <strong>{{ step.stepName }}</strong>
                </div>
                <div class="row muted" style="gap: 10px; font-size: 0.78rem">
                  <span v-if="step.statusCode !== null && step.statusCode !== undefined">
                    HTTP {{ step.statusCode }}
                  </span>
                  <span v-if="step.detectedCharset">{{ step.detectedCharset }}</span>
                  <span v-if="step.matchedCount !== null && step.matchedCount !== undefined">
                    命中 {{ step.matchedCount }}
                  </span>
                  <span>{{ step.elapsedMs }} ms</span>
                </div>
              </div>

              <div v-if="step.requestUrl" class="debug-meta-line">
                <span class="badge">{{ step.requestMethod || 'GET' }}</span>
                <code class="debug-url">{{ step.requestUrl }}</code>
              </div>

              <StatusBanner v-if="step.errorMessage" kind="error" :message="step.errorMessage" />

              <div v-if="step.extractedSummary" class="stack" style="gap: 4px">
                <span class="muted" style="font-size: 0.76rem">提取摘要</span>
                <pre class="debug-pre">{{ step.extractedSummary }}</pre>
              </div>

              <div v-if="step.sampleItems && step.sampleItems.length > 0" class="stack" style="gap: 4px">
                <span class="muted" style="font-size: 0.76rem">样本结果（{{ step.sampleItems.length }}）</span>
                <pre class="debug-pre">{{ step.sampleItems.join('\n') }}</pre>
              </div>

              <div v-if="step.rawPreview" class="stack" style="gap: 4px">
                <span class="muted" style="font-size: 0.76rem">响应预览</span>
                <pre class="debug-pre">{{ step.rawPreview }}</pre>
              </div>

              <div v-if="step.jsLogs && step.jsLogs.length > 0" class="stack" style="gap: 4px">
                <span class="muted" style="font-size: 0.76rem">JS 日志（{{ step.jsLogs.length }}）</span>
                <pre class="debug-pre">{{ step.jsLogs.join('\n') }}</pre>
              </div>
            </article>
          </div>
        </div>
      </div>
    </div>
  </Teleport>
</template>
