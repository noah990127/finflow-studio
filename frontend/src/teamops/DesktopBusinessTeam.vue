<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { businessTeam, desktopTeams, personalDesktop, type DesktopScope } from './desktopScopes'

// This chooser belongs only to team operations, never installation or device access.
const props = defineProps<{ actor: string; requested?: string; disabled: boolean }>()
const emit = defineEmits<{ change: [team?: DesktopScope] }>()
const teams = shallowRef<DesktopScope[]>([])
const selected = ref('')
const loading = ref(false)
const issue = ref('')
let version = 0
// Keep a removed or unavailable choice across refreshes. Another organization
// becoming the only one visible is not consent to redirect an existing task.
let preferred = props.requested === personalDesktop ? undefined : props.requested
function select(team?: DesktopScope) {
  if (team) preferred = team.id
  selected.value = team?.id ?? ''
  emit('change', team)
}
function choose(event: Event) {
  if (loading.value || props.disabled) return
  const id = (event.target as HTMLSelectElement).value
  const team = teams.value.find(team => team.id === id)
  if (!team) return
  issue.value = ''
  select(team)
}
async function load() {
  if (document.hidden || loading.value || props.disabled) return
  const current = ++version
  loading.value = true
  issue.value = ''
  try {
    const visible = await desktopTeams()
    if (current !== version) return
    teams.value = visible
    const team = businessTeam(visible, props.actor, preferred)
    if (preferred && !team) issue.value = '你已无法使用原组织，请重新核对。'
    select(team)
  } catch {
    if (current !== version) return
    teams.value = []
    issue.value = '暂时无法核对组织。'
    select()
  } finally { if (current === version) loading.value = false }
}
onMounted(() => {
  document.addEventListener('visibilitychange', load)
  void load()
})
onBeforeUnmount(() => {
  version++
  document.removeEventListener('visibilitychange', load)
})
</script>

<template>
  <p v-if="issue" class="tf-error" role="alert">{{ issue }}
    <button type="button" class="tf-link" :disabled="disabled || loading" @click="load">重新核对</button>
  </p>
  <label v-if="teams.length > 1 || (teams.length && !selected)" class="tf-field">工作组织
    <select :value="selected" :disabled="disabled || loading" @change="choose">
      <option value="" disabled>选择要使用的组织</option>
      <option v-for="team in teams" :key="team.id" :value="team.id">{{ team.name }}</option>
    </select>
  </label>
  <p v-else-if="teams.length" class="ux-caption">工作组织 · {{ teams[0]?.name }}</p>
  <p v-else-if="loading" role="status">正在核对组织…</p>
  <p v-else-if="!issue" class="ux-caption">当前没有团队工作，个人功能可正常使用。</p>
</template>
