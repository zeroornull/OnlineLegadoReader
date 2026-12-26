<script setup lang="ts">
defineProps<{
  kind?: 'error' | 'warning' | 'info' | 'success'
  title?: string
  message: string
  dismissible?: boolean
}>()

const emit = defineEmits<{
  dismiss: []
}>()
</script>

<template>
  <div class="banner" :class="`banner-${kind ?? 'info'}`" role="status">
    <div class="banner-body">
      <strong v-if="title" class="banner-title">{{ title }}</strong>
      <span>{{ message }}</span>
    </div>
    <button
      v-if="dismissible"
      type="button"
      class="banner-close"
      aria-label="关闭提示"
      @click="emit('dismiss')"
    >
      ×
    </button>
  </div>
</template>
