<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useScrollLock } from '../composables/useScrollLock'
import { computeScrollTopForIndex, computeVirtualWindow } from '../utils/virtualList'

export interface TocDrawerItem {
  key: string | number
  index: number
  title: string
  href?: string
  level?: number
  isVip?: boolean
}

const ROW_HEIGHT = 44

const props = defineProps<{
  open: boolean
  title?: string
  items: TocDrawerItem[]
  activeIndex: number
  activeHref?: string | null
  dark?: boolean
  showCacheAction?: boolean
}>()

const emit = defineEmits<{
  close: []
  select: [item: TocDrawerItem]
  openCache: []
}>()

const search = ref('')
useScrollLock(computed(() => props.open))
const reversed = ref(false)
const scrollTop = ref(0)
const viewportHeight = ref(480)
const scrollerRef = ref<HTMLElement | null>(null)
let resizeObserver: ResizeObserver | null = null

const filteredItems = computed(() => {
  const q = search.value.trim().toLowerCase()
  const base = reversed.value ? [...props.items].reverse() : props.items
  if (!q) return base
  return base.filter((item) => item.title.toLowerCase().includes(q))
})

const windowState = computed(() =>
  computeVirtualWindow({
    totalCount: filteredItems.value.length,
    itemHeight: ROW_HEIGHT,
    viewportHeight: viewportHeight.value,
    scrollTop: scrollTop.value,
    overscan: 10,
  }),
)

const visibleRows = computed(() =>
  filteredItems.value.slice(windowState.value.startIndex, windowState.value.endIndex),
)

function isActive(item: TocDrawerItem): boolean {
  if (props.activeHref && item.href) {
    return props.activeHref === item.href || props.activeHref.startsWith(`${item.href}#`)
  }
  return item.index === props.activeIndex
}

function handleScroll() {
  if (!scrollerRef.value) return
  scrollTop.value = scrollerRef.value.scrollTop
}

function measureViewport() {
  if (!scrollerRef.value) return
  viewportHeight.value = scrollerRef.value.clientHeight || 480
}

async function jumpToCurrent() {
  await nextTick()
  if (!scrollerRef.value) return
  measureViewport()
  const targetPos = filteredItems.value.findIndex((item) => isActive(item))
  if (targetPos < 0) return
  const top = computeScrollTopForIndex({
    targetIndex: targetPos,
    totalCount: filteredItems.value.length,
    itemHeight: ROW_HEIGHT,
    viewportHeight: viewportHeight.value,
  })
  scrollerRef.value.scrollTop = top
  scrollTop.value = top
}

function toggleReverse() {
  reversed.value = !reversed.value
  scrollTop.value = 0
  if (scrollerRef.value) scrollerRef.value.scrollTop = 0
}

function handleKeydown(ev: KeyboardEvent) {
  if (props.open && ev.key === 'Escape') {
    ev.stopPropagation()
    emit('close')
  }
}

watch(
  () => props.open,
  async (isOpen) => {
    if (isOpen) {
      await nextTick()
      measureViewport()
      await jumpToCurrent()
      if (scrollerRef.value && typeof ResizeObserver !== 'undefined') {
        resizeObserver?.disconnect()
        resizeObserver = new ResizeObserver(measureViewport)
        resizeObserver.observe(scrollerRef.value)
      }
    } else {
      resizeObserver?.disconnect()
    }
  },
)

watch(search, () => {
  scrollTop.value = 0
  if (scrollerRef.value) scrollerRef.value.scrollTop = 0
})

onMounted(() => {
  window.addEventListener('keydown', handleKeydown)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleKeydown)
  resizeObserver?.disconnect()
})
</script>

<template>
  <Teleport to="body">
    <Transition name="drawer-fade">
      <div v-if="open" class="drawer-backdrop" @click.self="emit('close')">
        <aside
          class="toc-drawer"
          :class="{ 'toc-drawer-dark': dark }"
          role="dialog"
          aria-modal="true"
          aria-label="目录"
        >
          <div class="toc-drawer-header">
            <div style="min-width: 0">
              <h3 class="toc-title ellipsis">{{ title || '目录' }}</h3>
              <span class="muted" style="font-size: 0.78rem">
                共 {{ items.length }} 章<template v-if="search.trim()"> · 匹配 {{ filteredItems.length }} 章</template>
              </span>
            </div>
            <div class="row" style="gap: 6px; flex-wrap: nowrap; flex-shrink: 0">
              <button
                v-if="showCacheAction"
                type="button"
                class="btn-ghost btn-xs"
                title="离线缓存章节"
                @click="emit('openCache')"
              >
                缓存
              </button>
              <button type="button" class="btn-icon" aria-label="关闭目录" @click="emit('close')">
                ×
              </button>
            </div>
          </div>

          <div class="toc-toolbar">
            <input
              v-model="search"
              type="search"
              enterkeyhint="search"
              autocapitalize="off"
              autocorrect="off"
              autocomplete="off"
              class="toc-search"
              placeholder="搜索章节名称..."
              aria-label="搜索章节"
            />
            <div class="row" style="gap: 6px; flex-wrap: nowrap">
              <button type="button" class="btn-ghost btn-sm" @click="jumpToCurrent">定位当前</button>
              <button type="button" class="btn-ghost btn-sm" @click="toggleReverse">
                {{ reversed ? '正序' : '倒序' }}
              </button>
            </div>
          </div>

          <div
            ref="scrollerRef"
            class="toc-viewport"
            @scroll.passive="handleScroll"
          >
            <div v-if="filteredItems.length === 0" class="toc-empty muted">
              {{ items.length === 0 ? '暂无目录数据' : '没有匹配的章节' }}
            </div>
            <div v-else :style="{ height: `${windowState.totalHeight}px`, position: 'relative' }">
              <div
                class="toc-window"
                :style="{ transform: `translateY(${windowState.offsetTop}px)` }"
              >
                <button
                  v-for="item in visibleRows"
                  :key="item.key"
                  type="button"
                  class="toc-row"
                  :class="{ 'toc-row-active': isActive(item) }"
                  :style="{
                    height: `${ROW_HEIGHT}px`,
                    paddingLeft: `${16 + (item.level ?? 0) * 14}px`,
                  }"
                  @click="emit('select', item)"
                >
                  <span class="toc-row-idx">{{ item.index + 1 }}</span>
                  <span class="toc-row-label">{{ item.title }}</span>
                  <span v-if="item.isVip" class="badge badge-warn" style="font-size: 0.68rem">VIP</span>
                </button>
              </div>
            </div>
          </div>
        </aside>
      </div>
    </Transition>
  </Teleport>
</template>
