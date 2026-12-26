<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { api, type InviteCodeDto } from '../api/client'

const invites = ref<InviteCodeDto[]>([])
const maxUses = ref(5)
const ttlHours = ref(72)
const error = ref('')

async function loadInvites() {
  error.value = ''
  try {
    invites.value = await api.listInvites()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加载邀请码失败'
  }
}

async function generateInvite() {
  error.value = ''
  try {
    await api.createInvite(maxUses.value, ttlHours.value)
    await loadInvites()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '生成邀请码失败'
  }
}

onMounted(() => {
  void loadInvites()
})
</script>

<template>
  <section class="stack">
    <div class="card stack">
      <h2 style="margin: 0">管理员控制台</h2>
      <p class="muted">管理注册邀请码与全站公共书源池（公共书源管理可在「搜索与书源」页面选择 PUBLIC 范围）。</p>
      <form class="row" @submit.prevent="generateInvite">
        <label>
          可用次数
          <input v-model.number="maxUses" type="number" min="1" max="1000" style="width: 90px" />
        </label>
        <label>
          有效期（小时）
          <input v-model.number="ttlHours" type="number" min="1" max="8760" style="width: 100px" />
        </label>
        <button type="submit">生成邀请码</button>
      </form>
      <p v-if="error" class="error">{{ error }}</p>
    </div>

    <div class="card stack">
      <h3 style="margin: 0">邀请码列表</h3>
      <p v-if="invites.length === 0" class="muted">暂无邀请码。</p>
      <div
        v-for="item in invites"
        :key="item.code"
        class="row"
        style="justify-content: space-between; border-bottom: 1px solid var(--border); padding-bottom: 8px"
      >
        <code>{{ item.code }}</code>
        <span class="muted">已用 {{ item.usedCount }} / {{ item.maxUses }}</span>
      </div>
    </div>
  </section>
</template>
