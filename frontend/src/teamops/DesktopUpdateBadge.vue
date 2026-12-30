<script setup lang="ts">
import { computed } from 'vue'
import { Laptop } from 'lucide-vue-next'
import { updateView } from './desktopUpdate'
import { useDesktopUpdates } from './desktopUpdateTracker'

const props = defineProps<{ actor: string }>()
const { observed } = useDesktopUpdates()
const item = computed(() => observed.value?.actor === props.actor ? observed.value.device : undefined)
const view = computed(() => item.value ? updateView(item.value) : undefined)
const hint = computed(() => item.value && view.value ? item.value.name + ' · ' + view.value.label +
  (view.value.progress == null ? '' : ' ' + view.value.progress + '%') : undefined)
</script>

<template>
  <b class="indicator" :title="hint">
    <Laptop :size="17"/>
    <span v-if="view?.progress != null" class="percent" aria-live="polite">{{ view.progress }}%</span>
    <i v-else-if="item?.update && view" :data-tone="view.tone"/>
  </b>
</template>

<style scoped>
.indicator { position:relative; display:inline-flex; flex:none; height:17px; width:17px }
.indicator i,.percent { position:absolute; top:-2px; right:-3px; border-radius:12px; background:#8493ab; box-shadow:0 0 0 1px white }
.indicator i { width:7px; height:7px }
i[data-tone=ok] { background:#128869 }
i[data-tone=warning] { background:#ba5204 }
.indicator .percent,i[data-tone=available],i[data-tone=active] { background:#205cc4 }
.indicator .percent { top:1px; left:50%; right:auto; transform:translateX(-50%); padding:1px 2px; font:600 10px/13px system-ui; color:white; font-variant-numeric:tabular-nums }
</style>
