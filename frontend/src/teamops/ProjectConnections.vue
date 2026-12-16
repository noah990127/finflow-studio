<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { CalendarCheck, FileText, MessageSquare, Settings2 } from 'lucide-vue-next'
import { useConnectors } from './useConnectors'
import { get } from './api'
import { message } from './formSupport'
import type { Directory, Project } from './types'
import type { MeetingRule } from './connectors'
import MeetingCapture from './MeetingCapture.vue'
import MeetingPrep from './MeetingPrep.vue'
import MeetingRuleDialog from './MeetingRuleDialog.vue'
import MeetingSpeakers from './MeetingSpeakers.vue'
import ProjectCalendar from './ProjectCalendar.vue'
import ProjectWeTask from './ProjectWeTask.vue'
import ProjectGroups from './ProjectGroups.vue'
import ProjectAutomation from './ProjectAutomation.vue'
import WeLinkProjectMeetings from './WeLinkProjectMeetings.vue'
import './forms.css'

const props = defineProps<{ project: Project; actor: string; directory: Directory; revision: number }>()
const emit = defineEmits<{
  close: []; changed: []; tasks: []; task: [id: string]; meeting: [id: string]; queued: []
}>()
const tenant = props.directory.tenant.id
const { connectors, connectorError, retryConnectors } = useConnectors(() => props.directory)
const missing = computed(() => {
  const enabled = connectors.value
  if (!enabled) return ''
  return [!enabled.outlook && 'Outlook', !enabled.wetask && 'WeTask', !enabled.welink && 'WeLink 企业会议',
    !enabled.chat && 'WeLink 群'].filter(Boolean).join('、')
})
const overlay = ref<'brief' | 'capture' | 'groups' | 'rule'>()
const groups = shallowRef<{ id: string; label: string }[]>()
const rule = shallowRef<MeetingRule>()
const groupError = ref('')
const ruleError = ref('')
const retry = ref(0)
function closeOverlay() {
  overlay.value = undefined
  retry.value++
}

watch([connectors, () => props.revision, retry], ([services], _, invalidate) => {
  let active = true
  invalidate(() => { active = false })
  groupError.value = ruleError.value = ''
  if (services?.chat) {
    void get<{ items: { id: string; label: string }[] }>(tenant, '/projects/' + encodeURIComponent(props.project.id) + '/chat-groups')
      .then(data => { if (active) groups.value = data.items })
      .catch(e => { if (active) { groups.value = undefined; groupError.value = message(e) } })
  } else groups.value = undefined
  if (services?.welink) {
    void get<MeetingRule>(tenant, '/meeting-rule', { unitId: props.project.unitId, projectId: props.project.id })
      .then(value => { if (active) rule.value = value })
      .catch(e => { if (active) { rule.value = undefined; ruleError.value = message(e) } })
  } else rule.value = undefined
}, { immediate: true })
</script>

<template>
  <el-drawer :model-value="true" append-to-body title="项目连接" class="tf-drawer" size="min(600px,100vw)"
    :before-close="() => emit('close')" :close-on-press-escape="!overlay" :close-on-click-modal="false">
    <div class="ux-surface tf-form connections">
      <header class="tf-stack">
        <h2>{{ project.name }}</h2>
        <div class="tf-row">
          <button class="tf-btn" @click="overlay = 'brief'"><CalendarCheck :size="16"/>会前简报</button>
          <button v-if="project.status === 'ACTIVE'" class="tf-btn" @click="overlay = 'capture'"><FileText :size="16"/>整理会议</button>
        </div>
      </header>
      <p v-if="connectorError" role="alert" class="tf-error">暂时无法读取企业服务。
        <button class="tf-link" @click="retryConnectors">重试</button>
      </p>
      <WeLinkProjectMeetings :directory="directory" :actor="actor" :project-id="project.id"
        :revision="revision" @meeting="emit('meeting', $event)"/>
      <MeetingSpeakers v-if="directory.managedProjects.includes(project.id)" :key="tenant + '/' + project.id + '/' + actor"
        :directory="directory" :actor="actor" :project-id="project.id" :revision="revision" @changed="emit('changed')"/>
      <ProjectCalendar v-if="connectors?.outlook" :tenant="tenant" :project="project" :revision="revision" @changed="emit('changed')"/>
      <section v-if="connectors?.chat" class="tf-stack">
        <div class="tf-row tf-between">
          <h3 class="ux-section-title tf-row"><MessageSquare :size="17"/>WeLink 沟通群</h3>
          <button class="tf-link" @click="overlay = 'groups'">{{ groups?.length ? '管理沟通群' : '关联 WeLink 群' }}</button>
        </div>
        <p v-if="groupError" role="alert" class="tf-error">{{ groupError }} <button class="tf-link" @click="retry++">重试</button></p>
        <div v-else-if="groups?.length" class="tf-row"><span class="tf-chip done" v-for="group in groups" :key="group.id">{{ group.label }}</span></div>
        <p class="tf-meta">仅接收成员主动分享的片段，不监听群聊。</p>
      </section>
      <ProjectWeTask v-if="connectors?.wetask" :tenant="tenant" :project="project" :revision="revision"
        @changed="emit('changed')" @tasks="emit('tasks')"/>
      <section v-if="connectors?.welink" class="tf-stack">
        <div class="tf-row tf-between">
          <h3 class="ux-section-title tf-row"><Settings2 :size="17"/>企业会议自动化</h3>
          <button class="tf-link" @click="overlay = 'rule'">会后自动派单</button>
        </div>
        <p class="tf-meta">企业 WeLink 送达获准的转写后，自动生成私密纪要草稿。发布需要你确认。</p>
        <p v-if="ruleError" role="alert" class="tf-error">{{ ruleError }} <button class="tf-link" @click="retry++">重试</button></p>
        <p v-else-if="rule"><span class="tf-chip" :class="{ done: rule.enabled }">{{ rule.enabled ? '已启用' : '未启用' }}</span>
          {{ rule.enabled ? '你主持的后续会议中，核实的指令可派到个人待办。' : '核对后手动派发行动项。' }}
        </p>
      </section>
      <ProjectAutomation :tenant="tenant" :project-id="project.id" :outlook="!!connectors?.outlook" :revision="revision" @changed="emit('changed')"/>
      <details v-if="connectors && missing">
        <summary>{{ missing }} 尚未开通</summary>
        <p class="tf-meta">个人桌面助手可单独使用。以下服务需由组织管理员接入。</p>
        <ul>
          <li v-if="!connectors.outlook">Outlook 日程与周期会议。请管理员配置本人工号和日历同步。</li>
          <li v-if="!connectors.wetask">WeTask 项目与进度回传。请管理员配置可选项目清单。</li>
          <li v-if="!connectors.welink">企业 WeLink 直接推送转写并按项目规则派单</li>
          <li v-if="!connectors.chat">WeLink 沟通群</li>
        </ul>
      </details>
    </div>
    <ProjectGroups v-if="overlay === 'groups' && connectors?.chat" :tenant="tenant" :project="project" @close="closeOverlay"/>
    <MeetingRuleDialog v-if="overlay === 'rule' && connectors?.welink" :directory="directory" :actor="actor"
      :project="project" @close="closeOverlay"/>
    <MeetingCapture v-if="overlay === 'capture'" :directory="directory" :actor="actor" :tenant="tenant" :project="project"
      @captured="emit('meeting', $event.id)" @queued="emit('queued')" @close="closeOverlay"/>
    <MeetingPrep v-if="overlay === 'brief'" :directory="directory" :project-id="project.id" :revision="revision"
      @task="emit('task', $event)" @close="closeOverlay"/>
  </el-drawer>
</template>

<style scoped>
.connections > :is(section,details) { border-top: 1px solid var(--el-border-color); margin-top: 18px; padding-top: 16px; }
.connections > .tf-stack, .connections > section :deep(.tf-stack) { gap: 8px; }
.connections > header { gap: 12px; }
.connections :deep(.ux-section-title svg) { color: #42618e; }
.connections :deep(.tf-row > *) { min-width: 0; max-width: 100%; }
.connections :deep(.tf-chip) { overflow-wrap: anywhere; }
.connections :deep(button:focus-visible) { outline: 2px solid #215fc8; outline-offset: 2px; }
.connections summary { min-height: 36px; cursor: pointer; font-size: 14px; line-height: 1.5; }
.connections summary:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
.connections ul { padding: 6px 0 0 20px; }
</style>
