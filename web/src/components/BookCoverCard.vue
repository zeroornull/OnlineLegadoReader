<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, type BookType } from '../api/client'
import { coverCache } from '../services/coverCache'
import { useAuthStore } from '../stores/auth'
import { getBookCoverGradient, sanitizeImageUrl } from '../utils/format'

const props = defineProps<{
  bookId?: number
  name: string
  author?: string
  type: BookType
  coverUrl?: string | null
  compact?: boolean
}>()

const auth = useAuthStore()
const imgFailed = ref(false)
const blobObjectUrl = ref<string | null>(null)
let reqSeq = 0

const safeCoverUrl = computed(() => {
  if (imgFailed.value) return null
  if (blobObjectUrl.value) return blobObjectUrl.value
  return sanitizeImageUrl(props.coverUrl)
})

const typeLabel = computed(() => {
  if (props.type === 'LOCAL_EPUB') return 'EPUB'
  if (props.type === 'LOCAL_TXT') return 'TXT'
  return '在线'
})

const gradientBg = computed(() => getBookCoverGradient(`${props.type}:${props.name}:${props.author ?? ''}`))

watch(
  () => [auth.user?.id, props.bookId, props.type, props.coverUrl] as const,
  async ([userId, bookId, type, coverUrl]) => {
    const seq = ++reqSeq
    imgFailed.value = false
    blobObjectUrl.value = null
    // For local EPUBs without a direct public coverUrl, deduplicate via module-level user-scoped cache
    if (type === 'LOCAL_EPUB' && bookId && !coverUrl && userId !== undefined) {
      const cachedUrl = await coverCache.getOrFetch(userId, bookId, () =>
        api.fetchLocalBookCoverBlob(bookId),
      )
      if (seq === reqSeq && auth.user?.id === userId) {
        blobObjectUrl.value = cachedUrl
      }
    }
  },
  { immediate: true },
)
</script>

<template>
  <div
    class="book-cover"
    :class="{ 'book-cover-compact': compact }"
    :style="safeCoverUrl ? undefined : { background: gradientBg }"
  >
    <img
      v-if="safeCoverUrl"
      :src="safeCoverUrl"
      :alt="name"
      class="book-cover-img"
      loading="lazy"
      referrerpolicy="no-referrer"
      @error="imgFailed = true"
    />
    <div v-else class="book-cover-fallback">
      <div class="book-cover-title">{{ name }}</div>
      <div v-if="!compact && author" class="book-cover-author">{{ author }}</div>
    </div>
    <span class="cover-type-badge" :class="`cover-type-${type.toLowerCase()}`">
      {{ typeLabel }}
    </span>
  </div>
</template>
