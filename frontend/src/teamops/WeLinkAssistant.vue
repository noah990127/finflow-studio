<script setup lang="ts">
import { computed, ref } from 'vue'
import { personalSpace } from './desktopScopes'
import type { Directory } from './types'
import DesktopDevicePanel from './DesktopDevicePanel.vue'
import './forms.css'

const props = defineProps<{ directory?: Directory; actor: string; projectId?: string; requested?: string }>()
const emit = defineEmits<{ close: []; meeting: [id: string, tenant: string] }>()
const current = computed(() => props.directory?.tenant ?? personalSpace)
const panel = ref<InstanceType<typeof DesktopDevicePanel>>()
const busy = computed(() => !!panel.value?.busy)
</script>

<template>
  <el-drawer :model-value="true" :title="projectId ? '从 WeLink 选择会议' : '桌面助手'" class="tf-drawer" append-to-body size="min(560px, 100vw)"
    :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" :before-close="() => emit('close')">
    <DesktopDevicePanel :key="actor + ':' + current.id" ref="panel" :scope="current"
      :directory="directory" :actor="actor" :project-id="projectId" :requested="requested"
      @close="emit('close')" @meeting="(id, tenant) => emit('meeting', id, tenant)"/>
  </el-drawer>
</template>
