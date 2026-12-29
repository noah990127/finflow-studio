<script setup lang="ts">
import { defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useDailyResults } from './stores/dailyResults'
import ProjectWorkbench from './views/ProjectWorkbench.vue'
import LoginView from './views/LoginView.vue'
import { useAssistantStore } from './stores/assistant'
import { useProjectsStore } from './stores/projects'
import { api, type AuthUser } from './api/client'

const DesktopWelcome = defineAsyncComponent(() => import('./teamops/DesktopWelcome.vue'))
const TeamWorkbench = defineAsyncComponent(() => import('./teamops/TeamWorkbench.vue'))
const teamRoute = ref('')
function syncTeamRoute() {
  teamRoute.value = /^#\/team(?:\?|$)/.test(location.hash) ? location.hash : ''
}
syncTeamRoute()

const invitation = ref(window.location.hash.startsWith('#/join?'))
const projects = useProjectsStore()
const assistant = useAssistantStore()
const user = ref<AuthUser | null>(null)
const resolvingSession = ref(true)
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
  <TeamWorkbench v-else-if="teamRoute" :key="teamRoute" :account="user.username" :admin="user.admin" @logout="logout" />
  <ProjectWorkbench v-else :project="projects.current" :loading="projects.loading" :error="projects.error" :account="user.username" :admin="user.admin" @logout="logout" />
  <DesktopWelcome v-if="!resolvingSession && user && !invitation" :key="user.username" :actor="user.username" />
</template>
