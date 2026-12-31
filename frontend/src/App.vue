<script setup lang="ts">
import { defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, provide, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { briefDrafts, briefDraftKey } from './teamops/briefDrafts'
import { useDailyResults } from './stores/dailyResults'
import ProjectWorkbench from './views/ProjectWorkbench.vue'
import LoginView from './views/LoginView.vue'
import { useAssistantStore } from './stores/assistant'
import { useProjectsStore } from './stores/projects'
import { api, type AuthUser } from './api/client'

import { provideDesktopUpdates } from './teamops/desktopUpdateTracker'
import { desktopManagerKey, personalDesktop } from './teamops/desktopScopes'

const WeLinkAssistant = defineAsyncComponent(() => import('./teamops/WeLinkAssistant.vue'))
const welcome = ref<{ hide: () => void }>()
const desktop = ref<{ requested: string }>()
const DesktopWelcome = defineAsyncComponent(() => import('./teamops/DesktopWelcome.vue'))
const TeamWorkbench = defineAsyncComponent(() => import('./teamops/TeamWorkbench.vue'))
const team = ref<InstanceType<typeof TeamWorkbench>>()
const teamRoute = ref('')
function syncTeamRoute() {
  teamRoute.value = /^#\/team(?:\?|$)/.test(location.hash) ? location.hash : ''
}
syncTeamRoute()

const invitation = ref(window.location.hash.startsWith('#/join?'))
const projects = useProjectsStore()
const assistant = useAssistantStore()
watch(teamRoute, (route, previous) => {
  if (previous && !route && !assistant.canInterrupt) projects.home()
}, { flush: 'sync' })
const user = ref<AuthUser | null>(null)
// An unsent personal goal can survive an in-tab visit to a team. Never put
// personal text in a team prop, a URL or persistent browser storage.
const personalGoal = ref('')
const teamInputs = briefDrafts()
provide(briefDraftKey,teamInputs)
watch(() => user.value?.username, actor => {
  personalGoal.value = ''
  teamInputs.reset(actor ?? '')
}, {flush:'sync'})
const resolvingSession = ref(true)
provideDesktopUpdates()
provide(desktopManagerKey, (requested = '') => {
  if (!user.value || invitation.value) return
  welcome.value?.hide()
  if (teamRoute.value && team.value?.openDesktop()) return
  desktop.value = { requested }
})
watch([teamRoute, () => user.value?.username], () => { desktop.value = undefined }, { flush: 'sync' })
function openMeeting(id: string, tenant: string) {
  if (!tenant || tenant === personalDesktop) return
  if (assistant.canInterrupt) {
    ElMessage.warning('请先完成或中止当前任务，再打开团队会议。')
    return
  }
  desktop.value = undefined
  window.location.hash = '/team?' + new URLSearchParams({ tenant, meeting: id })
}
const drafts=useDailyResults()
watch(()=>user.value?.username,actor=>drafts.start(actor ?? ''),{flush:'sync'})

async function resolveSession() {
  try {
    user.value = await api.me()
    await projects.initialize(user.value.username)
  } catch {
    user.value = null
    projects.reset()
  } finally {
    resolvingSession.value = false
  }
}

function login(authenticatedUser: AuthUser) {
  if (invitation.value) { history.replaceState(null, '', location.pathname + location.search + '#/'); invitation.value = false }
  user.value = authenticatedUser
  void projects.initialize(authenticatedUser.username)
}

async function logout() {
  try { await api.logout() } finally {
    // Explicit logout must not carry another account's shared destination forward.
    if (teamRoute.value || /^#\/(work-share|personal)/.test(window.location.hash)) {
      history.replaceState(null, '', `${location.pathname}${location.search}#/`)
      syncTeamRoute()
    }
    unauthorized()
  }
}

function unauthorized() {
  user.value = null
  projects.reset()
  // Let draft watchers unmount before clearing Pinia and the previous user's SSE.
  void nextTick(() => { if (!user.value) assistant.endUserSession() })
}

onMounted(() => {
  window.addEventListener('hashchange', syncTeamRoute)
  window.addEventListener('finflow:unauthorized', unauthorized)
  document.addEventListener('visibilitychange',drafts.sync)
  void resolveSession()
})
onBeforeUnmount(() => {
  document.removeEventListener('visibilitychange',drafts.sync)
  drafts.stop()
  window.removeEventListener('hashchange', syncTeamRoute)
  window.removeEventListener('finflow:unauthorized', unauthorized)
})
</script>
<template>
  <main v-if="resolvingSession" class="session-loading">正在打开工作台</main>
  <LoginView v-else-if="!user || invitation" @login="login" />
  <TeamWorkbench ref="team" v-else-if="teamRoute" :key="teamRoute" :account="user.username" :admin="user.admin" @logout="logout" />
  <ProjectWorkbench v-else v-model:personal-goal="personalGoal" :project="projects.current" :loading="projects.loading" :error="projects.error" :account="user.username" :admin="user.admin" @logout="logout" />
  <WeLinkAssistant v-if="desktop && user && !invitation" :key="user.username + ':' + desktop.requested" :actor="user.username"
    :requested="desktop.requested" @close="desktop = undefined" @meeting="openMeeting" />
  <DesktopWelcome ref="welcome" v-if="!resolvingSession && user && !invitation" :key="user.username" :actor="user.username" />
</template>
