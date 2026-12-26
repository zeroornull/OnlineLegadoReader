import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import {
  api,
  isOptionalEndpointError,
  type BookSourceDto,
  type CreateSourcePayload,
  type ImportSourcesResult,
  type SourceScope,
  type UpdateSourcePayload,
} from '../api/client'

export const useSourcesStore = defineStore('sources', () => {
  const items = ref<BookSourceDto[]>([])
  const loading = ref(false)
  const loaded = ref(false)
  const error = ref('')
  const notice = ref('')
  let requestGen = 0

  function reset() {
    requestGen += 1
    items.value = []
    loading.value = false
    loaded.value = false
    error.value = ''
    notice.value = ''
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
    try {
      await api.deleteSource(id)
      items.value = items.value.filter((s) => s.id !== id)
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
    load,
    createSource,
    importBatch,
    updateSource,
    toggleEnabled,
    removeSource,
    exportSourceJson,
    reset,
  }
})
