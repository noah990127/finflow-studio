<script setup lang="ts">
import { ArrowUpRight } from 'lucide-vue-next'
import { computed } from 'vue'
import type { Directory } from './types'
import { namesOf, dateTime } from './labels'
import { factId, factLink, factState, sections, type Fact } from './publications'

const props = defineProps<{ directory: Directory; facts: Fact[]; checked?: Set<string> }>()
const emit = defineEmits<{ toggle: [fact: Fact] }>()
const names = computed(() => namesOf(props.directory))
</script>

<template>
  <ul>
    <li v-for="fact in facts" :key="factId(fact)">
      <label>
        <input v-if="checked" type="checkbox" :aria-label="'引用' + fact.title" :checked="checked.has(factId(fact))"
          :disabled="checked.size >= 30 && !checked.has(factId(fact))" @change="emit('toggle', fact)" />
        <span>
          <strong>{{ fact.title }}</strong>
          <small class="ux-caption">{{ names.project(fact.projectId) }} · {{ sections[fact.key.kind] }} · {{ factState(fact) }} · {{ dateTime(fact.key.updatedAt) }} · v{{ fact.key.version }}</small>
          <span v-if="fact.detail">{{ fact.detail }}</span>
        </span>
      </label>
      <a class="team-link" :href="factLink(directory.tenant.id, fact)" target="_blank" rel="noopener noreferrer"
        :aria-label="'查看来源 ' + fact.title">来源<ArrowUpRight :size="13" /></a>
    </li>
  </ul>
</template>

<style scoped>
ul { padding: 0; margin: 0; }
li { display: flex; align-items: flex-start; gap: 10px; padding: 12px 0; }
li + li { border-top: 1px solid #edf0f5; }
label { flex: 1; display: flex; align-items: flex-start; gap: 10px; min-width: 0; }
label > span { display: grid; gap: 4px; min-width: 0; line-height: 1.5; color: #435570; overflow-wrap: anywhere; }
strong { color: #182f4c; font-weight: 600; }
small { color: #607591; font-size: var(--font-caption); }
input { width: 16px; height: 16px; margin: 3px 0; accent-color: #215fc8; flex-shrink: 0; }
a { flex-shrink: 0; padding: 3px 0; font-size: var(--font-control); min-height: 36px; }
</style>
