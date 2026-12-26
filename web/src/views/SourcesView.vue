<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { api, type BookSourceDto } from '../api/client'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const sources = ref<BookSourceDto[]>([])
const loading = ref(true)
const error = ref('')

// SSE Search
const query = ref('')
const searchLogs = ref<string[]>([])
let activeStream: EventSource | null = null

// Add source form
const newScope = ref<'PUBLIC' | 'PRIVATE'>('PRIVATE')
const newName = ref('')
const newUrl = ref('')
const newGroup = ref('')
const newRawJson = ref('{\n  "bookSourceName": "",\n  "bookSourceUrl": ""\n}')

async function loadSources() {
  loading.value = true
  error.value = ''
  try {
    sources.value = await api.listSources()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加载书源失败'
  } finally {
    loading.value = false
  }
}

function startSearch() {
  if (!query.value.trim()) return
  stopSearch()
  searchLogs.value = [`开始流式搜索：${query.value.trim()}`]
  activeStream = api.openSearchStream(query.value.trim())
  activeStream.addEventListener('status', (ev) => {
    searchLogs.value.push(`[status] ${(ev as MessageEvent).data}`)
  })
  activeStream.addEventListener('result', (ev) => {
    searchLogs.value.push(`[result] ${(ev as MessageEvent).data}`)
  })
  activeStream.addEventListener('done', (ev) => {
    searchLogs.value.push(`[done] ${(ev as MessageEvent).data}`)
    stopSearch()
  })
  activeStream.addEventListener('error', () => {
    searchLogs.value.push('[stream closed]')
    stopSearch()
  })
}

function stopSearch() {
  activeStream?.close()
  activeStream = null
}

async function addSource() {
  error.value = ''
  try {
    await api.createSource({
      scope: newScope.value,
      name: newName.value,
      sourceUrl: newUrl.value,
      groupName: newGroup.value || undefined,
      rawJson: newRawJson.value,
      enabled: true,
    })
    newName.value = ''
    newUrl.value = ''
    newGroup.value = ''
    await loadSources()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '添加书源失败'
  }
}

async function removeSource(id: number) {
  error.value = ''
  try {
    await api.deleteSource(id)
    await loadSources()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '删除书源失败'
  }
}

onMounted(() => {
  void loadSources()
})

onBeforeUnmount(() => {
  stopSearch()
})
</script>

<template>
  <section class="stack">
    <div class="card stack">
      <h2 style="margin: 0">SSE 流式搜索</h2>
      <form class="row" @submit.prevent="startSearch">
        <input v-model="query" placeholder="输入书名或作者..." style="flex: 1; min-width: 220px" />
        <button type="submit">流式搜索</button>
      </form>
      <div v-if="searchLogs.length > 0" class="stack">
        <code v-for="(line, idx) in searchLogs" :key="idx" class="muted">{{ line }}</code>
      </div>
    </div>

    <div class="card stack">
      <h3 style="margin: 0">导入 Legado 3.0 书源</h3>
      <form class="stack" @submit.prevent="addSource">
        <div class="row">
          <select v-model="newScope">
            <option value="PRIVATE">PRIVATE（仅自己可见）</option>
            <option v-if="auth.isAdmin" value="PUBLIC">PUBLIC（全站公共源池）</option>
          </select>
          <input v-model="newName" placeholder="书源名称" required />
          <input v-model="newUrl" placeholder="书源 URL (https://...)" required style="flex: 1" />
          <input v-model="newGroup" placeholder="分组（可选）" />
        </div>
        <textarea v-model="newRawJson" rows="4" placeholder="粘贴 Legado 书源 JSON" required />
        <div>
          <button type="submit">保存书源</button>
        </div>
      </form>
      <p v-if="error" class="error">{{ error }}</p>
    </div>

    <div class="card stack">
      <h3 style="margin: 0">书源列表（公共源池 + 我的私有源）</h3>
      <p v-if="loading" class="muted">加载中...</p>
      <p v-else-if="sources.length === 0" class="muted">暂无书源。仓库不预置任何书源，请按需导入。</p>
      <div v-else class="stack">
        <div
          v-for="src in sources"
          :key="src.id"
          class="row"
          style="justify-content: space-between; border-bottom: 1px solid var(--border); padding-bottom: 8px"
        >
          <div>
            <strong>{{ src.name }}</strong>
            <span
              class="badge"
              :class="src.scope === 'PUBLIC' ? 'badge-public' : 'badge-private'"
              style="margin-left: 8px"
            >
              {{ src.scope }}
            </span>
            <div class="muted">{{ src.sourceUrl }} · 健康度 {{ src.healthScore.toFixed(0) }}</div>
          </div>
          <button
            v-if="src.scope === 'PRIVATE' || auth.isAdmin"
            class="btn-danger"
            @click="removeSource(src.id)"
          >
            删除
          </button>
        </div>
      </div>
    </div>
  </section>
</template>
