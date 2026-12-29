<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { Bell, CheckCheck, ChevronRight } from 'lucide-vue-next'
import { get, write } from './api'
import { dateTime, namesOf } from './labels'
import type { Directory, Notice, NoticePage } from './types'
import TeamPager from './TeamPager.vue'
import PromptLibrary from './PromptLibrary.vue'

const props = defineProps<{ actor: string; tenant: string; directory: Directory; revision: number }>()
const emit = defineEmits<{ task: [id: string]; meeting: [id: string]; decision: [id: string]; org: []; project: [id: string]; brief: [id: string]; risk: [id: string]; progress: [id: string] }>()
const inbox = shallowRef<NoticePage>()
const flows = ref<InstanceType<typeof PromptLibrary>>()
const page = ref(1)
const size = 20
const open = ref(false)
const error = ref('')
const writing = ref(false)
const names = computed(() => namesOf(props.directory))
let sequence = 0

async function load() {
  const version = ++sequence
  try {
    const result = await get<NoticePage>(props.tenant, '/notices', open.value
      ? { page: page.value, size }
      : { page: 1, size: 1, unreadOnly: 'true' })
    if (version !== sequence) return
    if (open.value && page.value > 1 && !result.items.length) { page.value = 1; return }
    inbox.value = result
    error.value = ''
  } catch (e) {
    if (version === sequence) {
      error.value = (e as Error).message
      inbox.value = undefined
    }
  }
}

async function read(item?: Notice) {
  if (writing.value) return
  writing.value = true
  try {
    if (!item?.read) {
      await write(props.tenant, '/notices/read', item ? { id: item.id } : {})
      await load()
    }
    if (!item || !open.value) return
    open.value = false
    if (item.kind === 'task') emit('task', item.aggregateId)
    else if (item.kind === 'workflow') flows.value?.showNotice(item.aggregateId,item.action)
    else if (item.kind === 'decision') emit('decision', item.aggregateId)
    else if (item.kind === 'meeting') emit('meeting', item.aggregateId)
    else if (item.kind === 'project' && item.action === 'PROJECT_BRIEF') emit('brief', item.aggregateId)
    else if (item.kind === 'project' && item.action === 'PROJECT_PROGRESS') emit('progress', item.aggregateId)
    else if (item.kind === 'project' && item.action === 'PROJECT_RISK') emit('risk', item.aggregateId)
    else if (item.kind === 'project') emit('project', item.aggregateId)
    else emit('org')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    writing.value = false
  }
}
watch([page, () => props.revision], load, { immediate: true })
onBeforeUnmount(() => { sequence++ })
</script>

<template>
  <button class="bell" type="button" title="通知" aria-label="通知" @click="open = true">
    <Bell :size="17"/><span>通知</span>
    <strong v-if="inbox?.unread">{{ inbox.unread > 99 ? '99+' : inbox.unread }}</strong>
    <strong v-else-if="error" title="读取通知失败">!</strong>
  </button>
  <PromptLibrary ref="flows" :actor="actor" :tenant="tenant" inline-only/>
  <el-drawer v-model="open" title="通知" size="min(430px, 100vw)" append-to-body @open="load">
    <div class="summary">
      <span v-if="inbox" class="team-muted">{{ inbox.unread }} 条未读</span>
      <button class="team-link" type="button" :disabled="!inbox?.unread || writing" @click="read()">
        <CheckCheck :size="16"/>全部标为已读
      </button>
    </div>
    <p class="team-alert" role="alert" v-if="error">{{ error }} <button class="team-link" @click="load">重试</button></p>
    <p class="team-empty" v-else-if="!inbox">正在加载…</p>
    <p class="team-empty" v-else-if="!inbox.total">暂无通知</p>
    <template v-if="inbox">
      <button v-for="item in inbox.items" :key="item.id" type="button" :disabled="writing" class="notice" :class="{unread: !item.read}" @click="read(item)">
        <span>
          {{ item.title }}
          <small>{{ item.actor === '@teamops' ? '自动督办' : names.person(item.actor) }} · {{ dateTime(item.createdAt) }}</small>
        </span>
        <ChevronRight :size="16"/>
      </button>
      <TeamPager :page="page" :size="size" :total="inbox.total" @change="page = $event"/>
    </template>
  </el-drawer>
</template>
<style scoped>
.bell, .summary, .notice { display: flex; align-items: center; gap: 9px; }
.bell { background: none; border: 0; color: #52637a; flex: none; padding: 8px 2px; gap: 6px; }
.bell:hover { color: #215fc8; }
.bell strong { color: white; padding: 2px 5px; background: #c54134; border-radius: 10px; min-width: 18px; font-size: 11px; }
.summary { justify-content: space-between; padding-bottom: 16px; }
.notice { width: 100%; background: none; border: 0; border-top: 1px solid #e7edf3; padding: 15px 6px; text-align: left; color: #5d6f85; }
.notice:hover { background: var(--surface-subtle); }
.notice > span { flex: 1; line-height: 1.6; overflow-wrap: anywhere; }
.notice small { color: #74849b; display: block; margin-top: 4px; font-size: 12px; font-weight: 400; }
.notice::before { content: ''; width: 7px; height: 7px; border-radius: 50%; }
.unread { color: #162e49; font-weight: 600; }
.unread::before { background: #215fc8; }
@media (max-width:750px) { .bell span { display: none; } }
</style>
