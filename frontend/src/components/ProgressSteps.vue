<script setup lang="ts">
import { computed } from 'vue'
import { LoaderCircle } from 'lucide-vue-next'
import { progressStepState, type ProgressStep } from '../domain/progressSteps'

const props = defineProps<{ steps: ProgressStep[]; label: string; selectable?: boolean; selectedId?: string }>()
const emit = defineEmits<{ select: [id: string] }>()
const items = computed(() => props.steps.map(step => ({ ...step, state: progressStepState(step) })))
</script>

<template>
  <div class="progress-steps">
    <ol class="progress-step-list" :aria-label="label">
      <li v-for="(item, index) in items" :key="item.id" class="progress-step" :class="item.state.tone" :data-step-id="item.id" :data-status="item.status">
        <component :is="selectable ? 'button' : 'div'" class="progress-step-content"
          :type="selectable ? 'button' : undefined"
          :class="{ selected: selectable && selectedId === item.id }"
          :aria-pressed="selectable ? selectedId === item.id : undefined"
          @click="selectable && emit('select', item.id)">
          <span class="progress-step-marker" aria-hidden="true">
            <LoaderCircle v-if="item.state.tone === 'running'" class="progress-step-spinner" :size="17" :stroke-width="2.4" />
            <template v-else>{{ item.state.marker || index + 1 }}</template>
          </span>
          <span class="progress-step-copy">
            <strong class="progress-step-title">{{ item.title }}</strong>
            <span class="progress-step-status">{{ item.state.label }}<span v-if="selectable && selectedId === item.id" class="progress-step-selection"> · 当前查看</span></span>
            <span v-if="item.detail" class="progress-step-detail">{{ item.detail }}</span>
          </span>
        </component>
      </li>
    </ol>
  </div>
</template>

<style scoped>
.progress-steps { container-type: inline-size; min-width: 0; padding: 16px 0 4px; }
.progress-step-list { display: flex; gap: 16px; list-style: none; margin: 0; padding: 0; }
.progress-step { position: relative; flex: 1 1 0; min-width: 0; }
.progress-step:not(:last-child)::before { content: ''; position: absolute; top: 14px; left: 38px; right: -6px; border-top: 1px solid #dce4ed; pointer-events: none; }
.progress-step-content { display: flex; flex-direction: column; align-items: flex-start; gap: 10px; box-sizing: border-box; width: 100%; min-width: 0; padding: 0; border: 0; background: none; color: #43566d; font: inherit; text-align: left; line-height: 1.6; }
button.progress-step-content { cursor: pointer; border-radius: 4px; }
button.progress-step-content:focus-visible { outline: 2px solid #236dcc; outline-offset: 4px; }
button.progress-step-content:hover .progress-step-title { color: #236dcc; }
.progress-step-marker { display: flex; align-items: center; justify-content: center; box-sizing: border-box; width: 29px; height: 29px; flex-shrink: 0; border-radius: 50%; background: #f0f3f7; color: #748399; font-size: 12px; }
.progress-step-copy { display: block; min-width: 0; overflow-wrap: anywhere; }
.progress-step-title { display: block; color: #43566d; font-size: 12px; font-weight: 500; }
.progress-step-status, .progress-step-detail { display: block; margin-top: 5px; color: #748399; font-size: 11px; }
.progress-step-selection { color: #627895; }
.selected .progress-step-title { text-decoration: underline; text-decoration-color: #b8c6d6; text-underline-offset: 4px; }
.succeeded .progress-step-marker { color: #2c8065; background: #eaf5ee; }
.running .progress-step-marker { color: #236dcc; background: #eaf2ff; box-shadow: 0 0 0 3px #f3f7fe; }
.running .progress-step-status { color: #236dcc; font-weight: 500; }
.progress-step-spinner { animation: progress-spin 1.1s linear infinite; }
@keyframes progress-spin { to { transform: rotate(360deg); } }
@media (prefers-reduced-motion: reduce) { .progress-step-spinner { animation: none; } }
.waiting .progress-step-marker, .stopped .progress-step-marker { color: #947135; background: #fdf4e5; }
.failed .progress-step-marker { color: #b54747; background: #fceeee; }
@container (max-width: 620px) {
  .progress-step-list { flex-direction: column; gap: 16px; }
  .progress-step-content { flex-direction: row; gap: 10px; }
  .progress-step:not(:last-child)::before { top: 36px; bottom: -9px; left: 14px; right: auto; border-top: 0; border-left: 1px solid #dce4ed; }
  .progress-step-copy { padding-top: 3px; }
  .progress-step-status { margin-top: 3px; }
}
</style>
