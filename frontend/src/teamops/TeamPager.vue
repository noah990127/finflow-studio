<script setup lang="ts">
import { ChevronLeft, ChevronRight } from 'lucide-vue-next'
import { computed } from 'vue'
const props = defineProps<{ page: number; total: number; size: number }>()
defineEmits<{ change: [value: number] }>()
const pages = computed(() => Math.ceil(props.total / props.size))
</script>
<template>
  <div class="team-pagination" v-if="pages > 1">
    <span>共 {{ total }} 项</span>
    <button type="button" class="team-btn" title="上一页" aria-label="上一页" :disabled="page <= 1" @click="$emit('change', page - 1)">
      <ChevronLeft :size="16"/>
    </button>
    <span>{{ page }} / {{ pages }}</span>
    <button type="button" class="team-btn" title="下一页" aria-label="下一页" :disabled="page >= pages" @click="$emit('change', page + 1)">
      <ChevronRight :size="16"/>
    </button>
  </div>
</template>
