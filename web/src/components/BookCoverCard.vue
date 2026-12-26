<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { api, type BookType } from '../api/client'
import { getBookCoverGradient, sanitizeImageUrl } from '../utils/format'

const props = defineProps<{
  bookId?: number
  name: string
  author?: string
  type: BookType
  coverUrl?: string | null
  compact?: boolean
}>()

const imgFailed = ref(false)
const blobObjectUrl = ref<string | null>(null)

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

function revokeBlobUrl() {
  if (blobObjectUrl.value) {
    URL.revokeObjectURL(blobObjectUrl.value)
    blobObjectUrl.value = null
  }
}

watch(
  () => [props.bookId, props.type, props.coverUrl] as const,
  async ([bookId, type, coverUrl]) => {
    imgFailed.value = false
    revokeBlobUrl()
    // For local EPUBs without a direct public coverUrl, opportunistically try authenticated cover endpoint
    if (type === 'LOCAL_EPUB' && bookId && !coverUrl) {
      try {
        const blob = await api.fetchLocalBookCoverBlob(bookId)
        if (blob) {
          blobObjectUrl.value = URL.createObjectURL(blob)
        }
      } catch {
        // Optional endpoint; ignore silently
      }
    }
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  revokeBlobUrl()
})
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
