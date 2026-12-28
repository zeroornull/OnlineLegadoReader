import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type BookSourceDto,
  type CreateSourcePayload,
  type FullPoolProbeRequest,
  type FullPoolProbeStatusDto,
  type ImportSourcesResult,
  type SourceAutomationStatusDto,
  type SourceProbeItemDto,
  type SourceProbeRequest,
  type SourceProbeResponse,
  type SourceProbeSingleRequest,
  type SourceProbeSummaryDto,
  type SourceScope,
  type UpdateSourcePayload,
} from '../api/client'
import { formatProbeJobProgress, getProbeStatusMeta } from '../utils/format'

export const useSourcesStore = defineStore('sources', () => {
  const items = ref<BookSourceDto[]>([])
  const loading = ref(false)
  const loaded = ref(false)
  const error = ref('')
  const notice = ref('')
  const probing = ref(false)
  const probingSourceId = ref<number | null>(null)
  const probeSummaryByScope = ref<Partial<Record<SourceScope, SourceProbeSummaryDto>>>({})
  const automationStatus = ref<SourceAutomationStatusDto | null>(null)
  const lastProbeResultByScope = ref<Partial<Record<SourceScope, SourceProbeResponse>>>({})
  const fullProbeStatusByScope = ref<Partial<Record<SourceScope, FullPoolProbeStatusDto>>>({})
  const recoveryJobIdByScope = ref<Partial<Record<SourceScope, string>>>({})
  const startingFullProbe = ref(false)
  const startingFullProbeMode = ref<'full' | 'recovery' | null>(null)
  const cancellingFullProbe = ref(false)
  const probeUnavailable = ref(false)
  const FULL_PROBE_POLL_MS = 2000
  const pollTimers = new Map<SourceScope, ReturnType<typeof setTimeout>>()
  const pollingScopes = new Set<SourceScope>()
  const pollGenByScope = new Map<SourceScope, number>()
  let requestGen = 0

  function bumpPollGen(scope: SourceScope) {
    pollGenByScope.set(scope, (pollGenByScope.get(scope) ?? 0) + 1)
  }

  function getPollGen(scope: SourceScope): number {
    return pollGenByScope.get(scope) ?? 0
  }

  function stopFullProbePolling(scope?: SourceScope) {
    if (scope) {
      bumpPollGen(scope)
      const timer = pollTimers.get(scope)
      if (timer !== undefined) {
        clearTimeout(timer)
        pollTimers.delete(scope)
      }
      pollingScopes.delete(scope)
      return
    }
    bumpPollGen('PUBLIC')
    bumpPollGen('PRIVATE')
    for (const timer of pollTimers.values()) {
      clearTimeout(timer)
    }
    pollTimers.clear()
    pollingScopes.clear()
  }

  function setRecoveryJobId(scope: SourceScope, jobId: string | null) {
    const next = { ...recoveryJobIdByScope.value }
    if (jobId) next[scope] = jobId
    else delete next[scope]
    recoveryJobIdByScope.value = next
  }

  function isScopeRecoveryProbe(scope: SourceScope): boolean {
    const status = fullProbeStatusByScope.value[scope]
    return Boolean(status && recoveryJobIdByScope.value[scope] === status.jobId)
  }

  function clearFullProbeStatus(scope: SourceScope) {
    stopFullProbePolling(scope)
    setRecoveryJobId(scope, null)
    const next = { ...fullProbeStatusByScope.value }
    delete next[scope]
    fullProbeStatusByScope.value = next
  }

  function reset() {
    requestGen += 1
    stopFullProbePolling()
    items.value = []
    loading.value = false
    loaded.value = false
    error.value = ''
    notice.value = ''
    probing.value = false
    probingSourceId.value = null
    probeSummaryByScope.value = {}
    automationStatus.value = null
    lastProbeResultByScope.value = {}
    fullProbeStatusByScope.value = {}
    recoveryJobIdByScope.value = {}
    startingFullProbe.value = false
    startingFullProbeMode.value = null
    cancellingFullProbe.value = false
    probeUnavailable.value = false
  }

  function clearLastProbeResult(scope: SourceScope) {
    const next = { ...lastProbeResultByScope.value }
    delete next[scope]
    lastProbeResultByScope.value = next
  }

  const publicSources = computed(() =>
    items.value.filter((s) => s.scope === 'PUBLIC').sort((a, b) => b.healthScore - a.healthScore || a.name.localeCompare(b.name, 'zh-CN')),
  )

  const privateSources = computed(() =>
    items.value.filter((s) => s.scope === 'PRIVATE').sort((a, b) => b.healthScore - a.healthScore || a.name.localeCompare(b.name, 'zh-CN')),
  )

  const enabledCount = computed(() => items.value.filter((s) => s.enabled).length)

  async function load(force = false) {
    if (loading.value) return
    if (loaded.value && !force) return
    const gen = requestGen
    loading.value = true
    error.value = ''
    try {
      const nextItems = await api.listSources()
      if (gen !== requestGen) return
      items.value = nextItems
      loaded.value = true
    } catch (e) {
      if (gen !== requestGen) return
      error.value = e instanceof Error ? e.message : '加载书源失败'
    } finally {
      if (gen === requestGen) loading.value = false
    }
  }

  async function loadProbeSummary(scope: SourceScope): Promise<SourceProbeSummaryDto | null> {
    const gen = requestGen
    try {
      const summary = await api.getProbeSummary(scope)
      if (gen !== requestGen) return null
      probeUnavailable.value = false
      probeSummaryByScope.value = { ...probeSummaryByScope.value, [scope]: summary }
      return summary
    } catch (e) {
      if (gen !== requestGen) return null
      if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
        probeUnavailable.value = true
      }
      const next = { ...probeSummaryByScope.value }
      delete next[scope]
      probeSummaryByScope.value = next
      return null
    }
  }

  async function loadAutomationStatus(): Promise<SourceAutomationStatusDto | null> {
    const gen = requestGen
    try {
      const status = await api.getProbeStatus()
      if (gen !== requestGen) return null
      probeUnavailable.value = false
      automationStatus.value = status
      return status
    } catch (e) {
      if (gen !== requestGen) return null
      if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
        probeUnavailable.value = true
      }
      automationStatus.value = null
      return null
    }
  }

  async function probeBatch(payload: SourceProbeRequest): Promise<SourceProbeResponse | null> {
    if (probing.value || probingSourceId.value !== null) return null
    const gen = requestGen
    probing.value = true
    error.value = ''
    notice.value = ''
    try {
      const res = await api.probeSources(payload)
      if (gen !== requestGen) return null
      probeUnavailable.value = false
      lastProbeResultByScope.value = { ...lastProbeResultByScope.value, [payload.scope]: res }
      await Promise.all([load(true), loadProbeSummary(payload.scope), loadAutomationStatus()])
      return res
    } catch (e) {
      if (gen !== requestGen) return null
      if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
        probeUnavailable.value = true
        notice.value = '后端尚未启用书源批量测活接口（POST /api/sources/probe），待 app-api 联调后生效。'
        return null
      }
      error.value = e instanceof Error ? e.message : '批量测活失败'
      return null
    } finally {
      if (gen === requestGen) probing.value = false
    }
  }

  async function probeOne(
    source: BookSourceDto,
    payload: SourceProbeSingleRequest,
  ): Promise<SourceProbeItemDto | null> {
    if (probing.value || probingSourceId.value !== null) return null
    const gen = requestGen
    probingSourceId.value = source.id
    error.value = ''
    notice.value = ''
    try {
      const res = await api.probeSource(source.id, payload)
      if (gen !== requestGen) return null
      probeUnavailable.value = false
      await Promise.all([load(true), loadProbeSummary(source.scope)])
      const meta = getProbeStatusMeta(res.status, null, true)
      const latency = res.status === 'OK' ? ` ${res.latencyMs}ms` : ''
      const matched = res.status === 'OK' ? `（命中 ${res.matchedCount} 条）` : ''
      const disabledHint = res.autoDisabled ? '，已达到阈值并自动停用' : ''
      const errHint = res.error ? `：${res.error}` : ''
      notice.value = `「${res.sourceName || source.name}」测活结果：${meta.label}${latency}${matched}${disabledHint}${errHint}`
      return res
    } catch (e) {
      if (gen !== requestGen) return null
      if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
        probeUnavailable.value = true
        notice.value = '后端尚未启用单源测活接口（POST /api/sources/{id}/probe），待 app-api 联调后生效。'
        return null
      }
      error.value = e instanceof Error ? e.message : '单源测活失败'
      return null
    } finally {
      if (gen === requestGen) probingSourceId.value = null
    }
  }

  function scheduleFullProbePoll(scope: SourceScope, gen: number, scopePollGen: number) {
    if (!pollingScopes.has(scope) || gen !== requestGen || scopePollGen !== getPollGen(scope)) {
      return
    }
    const existing = pollTimers.get(scope)
    if (existing !== undefined) {
      clearTimeout(existing)
    }
    const timer = setTimeout(() => {
      pollTimers.delete(scope)
      if (!pollingScopes.has(scope) || gen !== requestGen || scopePollGen !== getPollGen(scope)) {
        return
      }
      void loadFullProbeStatus(scope, { resumePolling: true, isPollTick: true })
    }, FULL_PROBE_POLL_MS)
    pollTimers.set(scope, timer)
  }

  async function refreshAfterFullProbeDone(scope: SourceScope, gen: number) {
    if (gen !== requestGen) return
    await Promise.all([load(true), loadProbeSummary(scope), loadAutomationStatus()])
  }

  async function loadFullProbeStatus(
    scope: SourceScope,
    options?: { resumePolling?: boolean; isPollTick?: boolean },
  ): Promise<FullPoolProbeStatusDto | null> {
    const gen = requestGen
    const scopePollGen = getPollGen(scope)
    const resumePolling = options?.resumePolling ?? true
    const wasRunning = Boolean(fullProbeStatusByScope.value[scope]?.running)
    try {
      const status = await api.getFullPoolProbeStatus(scope)
      if (gen !== requestGen) return null
      if (!status) {
        if (scopePollGen === getPollGen(scope)) {
          stopFullProbePolling(scope)
        }
        setRecoveryJobId(scope, null)
        if (wasRunning) {
          const next = { ...fullProbeStatusByScope.value }
          delete next[scope]
          fullProbeStatusByScope.value = next
          await refreshAfterFullProbeDone(scope, gen)
        }
        return null
      }
      const isRecovery = recoveryJobIdByScope.value[scope] === status.jobId
      if (!isRecovery && recoveryJobIdByScope.value[scope]) {
        setRecoveryJobId(scope, null)
      }
      fullProbeStatusByScope.value = { ...fullProbeStatusByScope.value, [scope]: status }
      if (status.running && resumePolling) {
        if (scopePollGen === getPollGen(scope)) {
          pollingScopes.add(scope)
          scheduleFullProbePoll(scope, gen, scopePollGen)
        }
      } else {
        if (scopePollGen === getPollGen(scope)) {
          stopFullProbePolling(scope)
        }
        if (wasRunning || options?.isPollTick) {
          if (isRecovery && !status.cancelled && !status.errorMessage) {
            notice.value = formatProbeJobProgress(status, { recoveryOnly: true }).summaryText
          }
          await refreshAfterFullProbeDone(scope, gen)
        }
      }
      return status
    } catch (e) {
      if (gen !== requestGen) return null
      if (scopePollGen === getPollGen(scope)) {
        stopFullProbePolling(scope)
      }
      if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
        return null
      }
      if (options?.isPollTick) {
        error.value = e instanceof Error ? e.message : '轮询全池体检状态失败'
      }
      return null
    }
  }

  async function startFullProbe(
    payload: FullPoolProbeRequest,
  ): Promise<FullPoolProbeStatusDto | null> {
    if (
      startingFullProbe.value ||
      probing.value ||
      probingSourceId.value !== null ||
      fullProbeStatusByScope.value[payload.scope]?.running
    ) {
      return null
    }
    const gen = requestGen
    const scopePollGen = getPollGen(payload.scope)
    const isRecovery = payload.recoveryOnly === true
    startingFullProbe.value = true
    startingFullProbeMode.value = isRecovery ? 'recovery' : 'full'
    error.value = ''
    notice.value = ''
    try {
      const status = await api.startFullPoolProbe(payload)
      if (gen !== requestGen) return null
      setRecoveryJobId(payload.scope, isRecovery ? status.jobId : null)
      fullProbeStatusByScope.value = { ...fullProbeStatusByScope.value, [payload.scope]: status }
      if (status.running) {
        if (scopePollGen === getPollGen(payload.scope)) {
          pollingScopes.add(payload.scope)
          scheduleFullProbePoll(payload.scope, gen, scopePollGen)
        }
      } else {
        if (scopePollGen === getPollGen(payload.scope)) {
          stopFullProbePolling(payload.scope)
        }
        if (isRecovery && !status.cancelled && !status.errorMessage) {
          notice.value = formatProbeJobProgress(status, { recoveryOnly: true }).summaryText
        }
        await refreshAfterFullProbeDone(payload.scope, gen)
      }
      return status
    } catch (e) {
      if (gen !== requestGen) return null
      if (scopePollGen === getPollGen(payload.scope)) {
        stopFullProbePolling(payload.scope)
      }
      if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
        notice.value = '后端尚未启用全池体检接口（POST /api/sources/probe/full），待 app-api 联调后生效。'
        return null
      }
      error.value = e instanceof Error ? e.message : isRecovery ? '启动回血复测失败' : '启动全池体检失败'
      return null
    } finally {
      if (gen === requestGen) {
        startingFullProbe.value = false
        startingFullProbeMode.value = null
      }
    }
  }

  async function cancelFullProbe(scope: SourceScope): Promise<FullPoolProbeStatusDto | null> {
    if (cancellingFullProbe.value) return null
    const gen = requestGen
    const scopePollGen = getPollGen(scope)
    cancellingFullProbe.value = true
    error.value = ''
    notice.value = ''
    try {
      const status = await api.cancelFullPoolProbe(scope)
      if (gen !== requestGen) return null
      fullProbeStatusByScope.value = { ...fullProbeStatusByScope.value, [scope]: status }
      if (status.running) {
        if (scopePollGen === getPollGen(scope)) {
          pollingScopes.add(scope)
          scheduleFullProbePoll(scope, gen, scopePollGen)
        }
      } else {
        if (scopePollGen === getPollGen(scope)) {
          stopFullProbePolling(scope)
        }
        await refreshAfterFullProbeDone(scope, gen)
      }
      return status
    } catch (e) {
      if (gen !== requestGen) return null
      if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
        if (scopePollGen === getPollGen(scope)) {
          stopFullProbePolling(scope)
        }
        notice.value = '后端尚未启用停止体检接口（POST /api/sources/probe/full/cancel），待 app-api 联调后生效。'
        return null
      }
      error.value = e instanceof Error ? e.message : '停止全池体检失败'
      return null
    } finally {
      if (gen === requestGen) cancellingFullProbe.value = false
    }
  }

  async function createSource(payload: CreateSourcePayload): Promise<BookSourceDto> {
    error.value = ''
    notice.value = ''
    const created = await api.createSource(payload)
    items.value = [created, ...items.value]
    return created
  }

  async function importBatch(scope: SourceScope, rawJson: string): Promise<ImportSourcesResult> {
    error.value = ''
    notice.value = ''
    const result = await api.importSourcesJson(scope, rawJson)
    await load(true)
    notice.value = `导入完成：成功 ${result.imported} 条` + (result.skipped ? `，跳过 ${result.skipped} 条` : '') + (result.failed ? `，失败 ${result.failed} 条` : '')
    return result
  }

  async function updateSource(id: number, payload: UpdateSourcePayload): Promise<boolean> {
    error.value = ''
    notice.value = ''
    try {
      const updated = await api.updateSource(id, payload)
      const idx = items.value.findIndex((s) => s.id === id)
      if (idx >= 0) items.value[idx] = updated
      if (!probeUnavailable.value) {
        void loadProbeSummary(updated.scope)
      }
      return true
    } catch (e) {
      if (isOptionalEndpointError(e)) {
        notice.value = '后端尚未启用书源更新/启停接口（PATCH /api/sources/{id}），待 app-api 联调后生效。'
        return false
      }
      error.value = e instanceof Error ? e.message : '更新书源失败'
      return false
    }
  }

  async function toggleEnabled(source: BookSourceDto): Promise<boolean> {
    return await updateSource(source.id, { enabled: !source.enabled })
  }

  async function removeSource(id: number): Promise<boolean> {
    error.value = ''
    notice.value = ''
    const target = items.value.find((s) => s.id === id)
    try {
      await api.deleteSource(id)
      items.value = items.value.filter((s) => s.id !== id)
      if (target && !probeUnavailable.value) {
        void loadProbeSummary(target.scope)
      }
      return true
    } catch (e) {
      error.value = e instanceof Error ? e.message : '删除书源失败'
      return false
    }
  }

  async function exportSourceJson(source: BookSourceDto): Promise<string> {
    try {
      const detail = await api.getSource(source.id)
      if (detail.rawJson) return detail.rawJson
    } catch (e) {
      if (!isOptionalEndpointError(e)) {
        throw e
      }
    }
    return JSON.stringify(
      {
        bookSourceName: source.name,
        bookSourceUrl: source.sourceUrl,
        bookSourceGroup: source.groupName ?? '',
        enabled: source.enabled,
      },
      null,
      2,
    )
  }

  return {
    items,
    publicSources,
    privateSources,
    enabledCount,
    loading,
    loaded,
    error,
    notice,
    probing,
    probingSourceId,
    probeSummaryByScope,
    automationStatus,
    lastProbeResultByScope,
    fullProbeStatusByScope,
    startingFullProbe,
    startingFullProbeMode,
    cancellingFullProbe,
    probeUnavailable,
    isScopeRecoveryProbe,
    load,
    loadProbeSummary,
    loadAutomationStatus,
    probeBatch,
    probeOne,
    loadFullProbeStatus,
    startFullProbe,
    cancelFullProbe,
    stopFullProbePolling,
    clearFullProbeStatus,
    clearLastProbeResult,
    createSource,
    importBatch,
    updateSource,
    toggleEnabled,
    removeSource,
    exportSourceJson,
    reset,
  }
})
