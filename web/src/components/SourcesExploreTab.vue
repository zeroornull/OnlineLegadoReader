<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  api,
  isOptionalEndpointError,
  isServiceUnavailableError,
  type ExploreCategoryDto,
  type SearchResultItem,
} from '../api/client'
import { useBookshelfStore } from '../stores/bookshelf'
import { useSourcesStore } from '../stores/sources'
import { cleanAuthorDisplay } from '../utils/format'
import BookCoverCard from './BookCoverCard.vue'
import StatusBanner from './StatusBanner.vue'

const sourcesStore = useSourcesStore()
const bookshelf = useBookshelfStore()

const selectedSourceId = ref<number | null>(null)
const categories = ref<ExploreCategoryDto[]>([])
const activeCategory = ref<ExploreCategoryDto | null>(null)
const books = ref<SearchResultItem[]>([])
const page = ref(1)
const loadingCats = ref(false)
const loadingBooks = ref(false)
const error = ref('')
const notice = ref('')
const addingKey = ref<string | null>(null)
const addedKeys = ref<Set<string>>(new Set())

const availableSources = computed(() =>
  [...sourcesStore.items].sort((a, b) => Number(b.enabled) - Number(a.enabled) || b.healthScore - a.healthScore),
)

async function loadCategories() {
  if (!selectedSourceId.value) return
  loadingCats.value = true
  error.value = ''
  notice.value = ''
  categories.value = []
  activeCategory.value = null
  books.value = []
  page.value = 1
  try {
    const res = await api.getExploreCategories(selectedSourceId.value)
    categories.value = res.categories
    if (res.categories.length === 0) {
      notice.value = '该书源未配置发现页分类规则（exploreUrl）。'
    }
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      notice.value = '后端尚未启用发现页分类接口（GET /api/sources/{id}/explore）。'
    } else {
      error.value = e instanceof Error ? e.message : '加载发现分类失败'
    }
  } finally {
    loadingCats.value = false
  }
}

async function selectCategory(cat: ExploreCategoryDto, targetPage = 1) {
  if (cat.isHeader || !selectedSourceId.value) return
  activeCategory.value = cat
  page.value = targetPage
  loadingBooks.value = true
  error.value = ''
  notice.value = ''
  try {
    books.value = await api.getExploreBooks(selectedSourceId.value, cat.url, targetPage)
  } catch (e) {
    if (isOptionalEndpointError(e) || isServiceUnavailableError(e)) {
      notice.value = '后端尚未启用发现页书籍接口（GET /api/sources/{id}/explore/books）。'
    } else {
      error.value = e instanceof Error ? e.message : '加载分类书籍失败'
    }
  } finally {
    loadingBooks.value = false
  }
}

async function addToShelf(item: SearchResultItem) {
  addingKey.value = item.key
  error.value = ''
  notice.value = ''
  try {
    const added = await bookshelf.addBook({
      bookId: item.bookId,
      sourceId: item.sourceId ?? selectedSourceId.value,
      bookUrl: item.bookUrl,
      name: item.name,
      author: item.author,
      coverUrl: item.coverUrl,
      intro: item.intro,
      latestChapter: item.latestChapter,
    })
    if (added) {
      addedKeys.value.add(item.key)
      notice.value = `已将《${item.name}》加入书架`
    } else if (bookshelf.notice) {
      notice.value = bookshelf.notice
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加入书架失败'
  } finally {
    addingKey.value = null
  }
}

watch(
  () => availableSources.value,
  (list) => {
    if (selectedSourceId.value === null && list.length > 0) {
      selectedSourceId.value = list[0]?.id ?? null
    }
  },
  { immediate: true },
)
</script>

<template>
  <div class="stack">
    <div class="card stack">
      <div class="row explore-source-row">
        <select
          v-model="selectedSourceId"
          aria-label="选择发现书源"
          class="explore-source-select"
        >
          <option v-if="availableSources.length === 0" :value="null">暂无可用书源</option>
          <option v-for="src in availableSources" :key="src.id" :value="src.id">
            {{ src.name }}（{{ src.scope }}{{ src.enabled ? '' : ' · 已停用' }}）
          </option>
        </select>
        <button
          type="button"
          class="explore-load-btn"
          :disabled="!selectedSourceId || loadingCats"
          @click="loadCategories"
        >
          {{ loadingCats ? '加载中...' : '加载分类' }}
        </button>
      </div>

      <StatusBanner v-if="error" kind="error" :message="error" dismissible @dismiss="error = ''" />
      <StatusBanner v-if="notice" kind="info" :message="notice" dismissible @dismiss="notice = ''" />

      <div v-if="categories.length > 0" class="explore-categories">
        <template v-for="(cat, idx) in categories" :key="`${cat.title}-${idx}`">
          <div v-if="cat.isHeader" class="explore-cat-header">{{ cat.title }}</div>
          <button
            v-else
            type="button"
            class="pill"
            :class="{ active: activeCategory?.url === cat.url && activeCategory?.title === cat.title }"
            @click="selectCategory(cat, 1)"
          >
            {{ cat.title }}
          </button>
        </template>
      </div>
    </div>

    <div v-if="loadingBooks" class="card stack">
      <div class="skeleton-line" />
      <div class="skeleton-line" />
      <div class="skeleton-line" style="width: 70%" />
    </div>

    <div v-else-if="activeCategory && books.length === 0 && !error && !notice" class="card empty-state">
      <p class="muted" style="margin: 0">分类「{{ activeCategory.title }}」暂无书籍结果。</p>
    </div>

    <template v-else-if="books.length > 0">
      <div class="row" style="justify-content: space-between">
        <span class="muted" style="font-size: 0.85rem">
          {{ activeCategory?.title }} · 第 {{ page }} 页 · {{ books.length }} 本
        </span>
        <div class="row" style="gap: 6px">
          <button
            type="button"
            class="btn-ghost btn-xs"
            :disabled="page <= 1 || loadingBooks"
            @click="activeCategory && selectCategory(activeCategory, page - 1)"
          >
            上一页
          </button>
          <button
            type="button"
            class="btn-ghost btn-xs"
            :disabled="loadingBooks"
            @click="activeCategory && selectCategory(activeCategory, page + 1)"
          >
            下一页
          </button>
        </div>
      </div>

      <div class="stack">
        <article v-for="item in books" :key="item.key" class="card search-result-card">
          <div class="search-result-cover">
            <BookCoverCard
              :name="item.name"
              :author="cleanAuthorDisplay(item.author)"
              type="ONLINE"
              :cover-url="item.coverUrl"
              compact
            />
          </div>
          <div class="search-result-body">
            <div class="row" style="gap: 8px">
              <strong style="font-size: 1rem">{{ item.name }}</strong>
              <span v-if="item.kind" class="badge">{{ item.kind }}</span>
              <span class="badge">{{ item.sourceName }}</span>
            </div>
            <div class="muted" style="font-size: 0.85rem">
              作者：{{ cleanAuthorDisplay(item.author) || '未知' }}
              <template v-if="item.latestChapter"> · 最新：{{ item.latestChapter }}</template>
            </div>
            <p v-if="item.intro" class="search-intro">{{ item.intro }}</p>
          </div>
          <div class="search-result-actions">
            <button
              type="button"
              class="btn-sm"
              :disabled="addingKey === item.key || addedKeys.has(item.key)"
              @click="addToShelf(item)"
            >
              {{ addedKeys.has(item.key) ? '已在书架' : addingKey === item.key ? '添加中...' : '加入书架' }}
            </button>
          </div>
        </article>
      </div>
    </template>
  </div>
</template>
