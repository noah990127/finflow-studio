<script setup lang="ts">
import { computed } from 'vue'
import { ArrowRight, Check, ClipboardList, Link2, UsersRound } from 'lucide-vue-next'
import type { Directory } from './types'
import type { Destination } from './teamShortcuts'

const props = defineProps<{ directory: Directory; admin: boolean }>()
const emit = defineEmits<{ shortcut: [target: Destination] }>()
const size = computed(() => props.directory.members.filter(m => m.enabled && m.accountEnabled !== false).length)
const alone = computed(() => size.value < 2 && props.directory.tenant.role === 'ADMIN')
const hasProject = computed(() => props.directory.managedProjects.length > 0)
</script>

<template>
  <section class="start ux-surface" aria-label="开始团队协作">
    <div v-if="directory.tenant.role === 'ADMIN'" class="steps" aria-label="团队设置进度">
      <span class="ready"><Check :size="14"/>组织已建</span>
      <ArrowRight :size="14"/>
      <span :class="alone ? 'current' : 'ready'"><Check v-if="!alone" :size="14"/>{{ alone ? '加入同事' : size + ' 人已加入' }}</span>
      <ArrowRight :size="14"/>
      <span :class="{ current: !alone }">首次交办</span>
    </div>
    <div class="intro">
      <span class="symbol"><UsersRound v-if="alone" :size="22"/><ClipboardList v-else :size="22"/></span>
      <div>
        <h3 class="ux-section-title">{{ alone ? '还没有任务，先添加一位成员' : '还没有任务，先交办一件事' }}</h3>
        <p v-if="alone">同事已有账号，就用账号添加。人多时可以直接从表格粘贴名单。</p>
        <p v-else>说清楚谁在何时交付什么，核对后派发。对方在个人工作台认领，进展会自动更新到这里。</p>
        <div class="choices" v-if="alone">
          <button class="team-btn primary" @click="emit('shortcut', { action: 'member' })">添加成员</button>
          <button class="team-btn" @click="emit('shortcut', { action: 'batch' })">粘贴名单</button>
          <button v-if="admin" class="team-link" @click="emit('shortcut', { action: 'invite' })">邀请新账号</button>
        </div>
        <div class="choices" v-else>
          <button class="team-btn primary" @click="emit('shortcut', { action: 'task' })">交办第一项任务</button>
          <button class="team-link" @click="emit('shortcut', { action: 'goal' })">从目标拆分工作</button>
          <button class="team-link" @click="emit('shortcut', { action: 'capture' })">从会议提取</button>
        </div>
      </div>
    </div>
    <div class="optional" v-if="hasProject || directory.managedUnits.length">
      <Link2 :size="16"/>
      <span>{{ hasProject ? '要让例会和工单自动归到项目？' : '需要按项目管理会议和工单时再建项目。' }}</span>
      <button class="team-link" @click="emit('shortcut', { action: 'connect' })">
        {{ hasProject ? '绑定会议或 WeTask' : '创建并连接项目' }}<ArrowRight :size="14"/>
      </button>
    </div>
  </section>
</template>

<style scoped>
.start { width: min(100%, 680px); box-sizing: border-box; margin: 0 auto; padding: clamp(18px, 3vw, 36px); overflow-wrap: anywhere; }
.intro, .steps, .steps span, .choices, .optional { display: flex; align-items: center; gap: 12px; }
.steps, .optional { color: #5c708a; font-size: var(--font-body, 14px); }
.steps { margin-bottom: 24px; flex-wrap: wrap; }
.steps span { gap: 4px; }
.ready svg { color: #147865; }
.current { color: #215fc8; font-weight: 600; }
.intro { align-items: flex-start; }
.symbol { display: grid; flex: none; place-items: center; width: 42px; height: 42px; border-radius: 12px; background: #edf4ff; color: #215fc8; }
h3 { margin: 0; }
.intro p { margin: 8px 0 16px; color: #526782; }
.choices, .optional { flex-wrap: wrap; gap: 6px 16px; }
.optional { margin-top: 22px; padding-top: 14px; border-top: 1px solid #e6ebf2; gap: 4px 8px; }
.optional span { flex: 1 1 170px; }
.team-link { min-height: 36px; }
@media (max-width:480px) {
  .steps { gap: 6px; }
  .symbol, .optional > svg { display: none; }
}
</style>
