<script setup lang="ts">
import { Download, ExternalLink } from 'lucide-vue-next'
import { dateTime } from './labels'
import { evidenceLink } from './formSupport'
import { attachmentLabel, evidencePath } from './personalEvidence'
import type { Proof } from './stages'

defineProps<{ proof: Proof; tenant: string; author: string }>()
</script>

<template>
  <div class="proof">
    <p class="ux-caption">{{ proof.type === 'CHILD' ? '子任务负责人' : '提交人' }} {{ author }} · 任务版本 {{ proof.version }} · {{ dateTime(proof.createdAt) }}</p>
    <p class="tf-pre">{{ proof.type === 'CHILD' ? proof.label : proof.note }}</p>
    <a v-if="proof.attachment" class="tf-link" :download="proof.attachment.name"
      :href="evidencePath(tenant, proof.taskId, proof.version)">
      <Download :size="15" aria-hidden="true" /> <span>{{ attachmentLabel(proof.attachment) }}</span>
    </a>
    <a v-if="evidenceLink(proof.evidenceUrl)" class="tf-link" target="_blank" rel="noopener noreferrer"
      :href="evidenceLink(proof.evidenceUrl)">
      <ExternalLink :size="15" aria-hidden="true" /> 查看成果链接
    </a>
  </div>
</template>

<style scoped>
.proof {
  display: grid;
  gap: 8px;
  grid-template-columns: minmax(0, 1fr);
  padding: 12px;
  background: var(--surface-subtle);
  border-radius: 8px;
}
.proof a { justify-self: start; max-width: 100%; text-align: left; }
.proof a span { min-width: 0; }
.proof .tf-pre { max-height: 12em; overflow: auto; }
</style>
