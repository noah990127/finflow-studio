<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ArrowUpRight, Download, Eye } from 'lucide-vue-next'
import { evidenceLink } from './formSupport'
import { attachmentLabel, evidenceFiles } from './personalEvidence'
import { previewPath, resultVersions, versionLabel } from './taskWorkspace'
import { dateTime } from './labels'
import type { Activity, Task } from './types'

const props = defineProps<{
  task:Task; history:Activity[]; tenant:string; actorName:(name:string)=>string; disabled:boolean; reviewing:boolean
}>()
const historical = defineModel<boolean>('historical',{required:true})
const versions = computed(()=>resultVersions(props.task,props.history))
const selected = ref(0)
const current = computed(()=>versions.value.find(row=>row.version===selected.value) ?? versions.value[0])
const pending = computed(()=>props.task.status==='SUBMITTED' && versions.value[0]?.action==='SUBMIT')
const files = computed(()=>current.value ? evidenceFiles(props.tenant,props.task.id,current.value) : [])
const index = ref(-1)
const frame = computed(()=>current.value && !props.disabled && files.value[index.value] &&
  previewPath(props.tenant,props.task.id,current.value.version,index.value))
// Opening a different action must not make an older record look current.
watch([()=>props.disabled,()=>props.reviewing],()=>{index.value=-1})
watch([()=>props.tenant,()=>props.task.id,()=>props.task.version],()=>{
  index.value=-1
  selected.value=0
})
watch(selected,value=>{index.value=-1;historical.value=!!value && pending.value},{immediate:true})
</script>
<template>
  <section v-if="current" class="tf-card tf-stack delivery" :aria-label="pending?'本次交付':'任务成果'">
    <div class="tf-row tf-between">
      <h3 class="ux-section-title">{{ pending?'本次交付':'任务成果' }}</h3>
      <select v-if="versions.length>1" v-model.number="selected" :disabled="disabled || reviewing" aria-label="切换交付记录">
        <option v-for="(item,i) in versions" :key="item.version" :value="i ? item.version : 0">
          {{ versionLabel(task,item,history) }} · v{{item.version}}
        </option>
      </select>
      <span v-else class="tf-meta">{{pending?'v'+current.version:versionLabel(task,current,history)+' · v'+current.version}}</span>
    </div>
    <p v-if="selected" class="tf-alert" role="status">正在查看历史记录。{{pending?'返回最新记录后再验收。':''}}
      <button class="tf-link" type="button" @click="selected=0">回到最新记录</button>
    </p>
    <div class="tf-row tf-between">
      <strong>{{current.action==='SUBMIT'?'提交说明':'进展说明'}}</strong>
      <span class="ux-caption">{{actorName(current.actor)}} · {{dateTime(current.createdAt)}}</span>
    </div>
    <p v-if="current.note" class="tf-pre">{{current.note}}</p>
    <p v-if="files.length>1">本次共提交 {{files.length}} 份附件，请逐份核对后验收。</p>
    <div v-for="(link,i) in files" :key="link.href" class="file">
      <div class="tf-row tf-between">
        <a class="tf-link snapshot" :aria-label="'下载交付物 '+link.file.name" :download="link.file.name" :href="link.href">
          <Download :size="15" />下载交付物 · {{ attachmentLabel(link.file) }}
        </a>
        <button type="button" class="tf-link" :disabled="disabled" :aria-expanded="index===i" :aria-label="'预览 '+link.file.name" @click="index=index===i?-1:i">
          <Eye :size="15"/>{{index===i?'收起预览':'预览'}}
        </button>
      </div>
      <iframe v-if="index===i && frame" :key="frame" :src="frame" :title="'只读预览 '+link.file.name"
        :sandbox="link.file.format.toLowerCase()==='pdf'?undefined:''" referrerpolicy="no-referrer" />
    </div>
    <a v-if="evidenceLink(current.evidenceUrl)" class="tf-link" target="_blank" rel="noopener noreferrer"
      :href="evidenceLink(current.evidenceUrl)">{{pending && !selected?'查看本次交付物':'查看成果'}}<ArrowUpRight :size="14" /></a>
    <p v-else-if="current.noEvidenceReason" class="tf-meta">无需交付物 · {{current.noEvidenceReason}}</p>
    <p v-if="files.length" class="ux-caption">交付时的只读副本。修改个人原件不会覆盖这份记录。</p>
  </section>
</template>
<style scoped>
.delivery { min-width:0;gap:8px; }
.delivery select { font:inherit; max-width:100%; min-height:36px; background:var(--surface); border-radius:6px; padding:4px; color:inherit; }
.delivery iframe { width:100%;height:min(58vh,580px);border:0; }
.delivery .snapshot { max-width:100%;text-align:left;overflow-wrap:anywhere; }
.delivery a { justify-self:start; }
</style>
