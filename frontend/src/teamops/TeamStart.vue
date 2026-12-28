<script setup lang="ts">
import { computed } from 'vue'
import { Check, ClipboardList, UsersRound } from 'lucide-vue-next'
import type { Directory } from './types'
import type { Destination } from './teamShortcuts'

const props = defineProps<{ directory: Directory; admin: boolean }>()
const emit = defineEmits<{ shortcut: [target: Destination] }>()
const size = computed(() => props.directory.members.filter(m => m.enabled && m.accountEnabled !== false).length)
const alone = computed(() => size.value < 2 && props.directory.tenant.role === 'ADMIN')
</script>

<template>
  <section class="start ux-surface" aria-label="开始团队协作">
    <div v-if="!alone && directory.tenant.role === 'ADMIN'" class="steps">
      <Check :size="14"/>{{ size }} 人已加入
    </div>
    <div class="intro">
      <span class="symbol"><UsersRound v-if="alone" :size="22"/><ClipboardList v-else :size="22"/></span>
      <div>
        <h3 class="ux-section-title">{{ alone ? '还没有任务，先添加一位成员' : '还没有任务，先交办一件事' }}</h3>
        <p v-if="alone">输入同事的工号或账号。一次添加多人可直接粘贴名单。</p>
        <p v-else>在上方输入谁在何时交付什么。对方在个人工作台更新进展后，这里会同步显示。</p>
        <div class="choices" v-if="alone">
          <button class="team-btn primary" @click="emit('shortcut', { action: 'member' })">添加成员</button>
          <button class="team-btn" @click="emit('shortcut', { action: 'batch' })">粘贴名单</button>
          <button v-if="admin" class="team-link" @click="emit('shortcut', { action: 'invite' })">邀请新账号</button>
        </div>
        <div class="choices" v-else>
          <button class="team-btn primary" @click="emit('shortcut', { action: 'task' })">交办第一项任务</button>
          <button class="team-link" @click="emit('shortcut', { action: 'capture' })">从会议提取</button>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.start { width: min(100%, 680px); box-sizing: border-box; margin: 0 auto; padding: clamp(18px, 3vw, 36px); overflow-wrap: anywhere; }
.intro, .steps, .choices { display: flex; align-items: center; gap: 12px; }
.steps { margin-bottom: 18px; flex-wrap: wrap; color: #5c708a; font-size: var(--font-body, 14px); }
.intro { align-items: flex-start; }
.symbol { display: grid; flex: none; place-items: center; width: 42px; height: 42px; border-radius: 12px; background: #edf4ff; color: #215fc8; }
h3 { margin: 0; }
.intro p { margin: 8px 0 16px; color: #526782; }
.choices { flex-wrap: wrap; gap: 6px 16px; }
.team-link { min-height: 36px; }
@media (max-width:480px) {
  .steps { gap: 6px; }
  .symbol { display: none; }
}
</style>
