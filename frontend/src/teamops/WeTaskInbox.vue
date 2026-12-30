<script setup lang="ts">
import { computed, defineAsyncComponent, ref, watch } from 'vue'
import { ChevronRight, Copy, RefreshCw } from 'lucide-vue-next'
import { ElMessage } from 'element-plus'
import { dateTime } from './labels'
import { automationLabel, sourceIssue, weTaskPageSize, type WeTaskInboxPage } from './weTaskInbox'
import DesktopAccounts from './DesktopAccounts.vue'
import WeTaskAutomatic from './WeTaskAutomatic.vue'
import TeamPager from './TeamPager.vue'
import { workKey } from './weTaskWork'
const WeTaskDetail = defineAsyncComponent(() => import('./WeTaskDetail.vue'))

const props = defineProps<{
  projectId?: string; data?: WeTaskInboxPage; loading: boolean; failed: boolean; page: number; compact: boolean; reviewOnly: boolean; searching?: boolean
}>()
const emit = defineEmits<{ change: [page: number]; filter: [only: boolean]; refresh: []; reload: []; recheck: [] }>()
const heading = ref<HTMLHeadingElement>()
const all = ref(false)
const selected = ref('')
const active = computed(() => props.data?.items.find(row => workKey(row) === selected.value))
const source = computed(() => props.data?.sources.find(row => row.tenantId === active.value?.tenantId))
// No detached copy of a previous tenant's snapshot may remain readable on a switch or revocation.
watch(active, item => {
  if (!item && selected.value) {
    selected.value = ''
    if (!props.failed) ElMessage.info('待办已更新，这张工单已移出当前列表。')
  }
})
const preview = computed(() => props.compact && !props.reviewOnly && props.page === 1 && !all.value)
const items = computed(() => {
  const rows = props.data?.items ?? []
  return preview.value ? rows.slice(0, 2) : rows
})
const checking = computed(() => props.data?.sources.some(s => s.state === 'CHECKING'))
const errors = computed(() => props.data?.sources.filter(s => sourceIssue(s.state)) ?? [])
const authErrors = computed(() => errors.value.filter(s => s.state === 'LOGIN_REQUIRED' || s.state === 'MISMATCH'))
const sourceErrors = computed(() => errors.value.filter(s => !authErrors.value.includes(s)))
watch(() => props.page, () => {
  heading.value?.focus({ preventScroll: true })
  heading.value?.scrollIntoView({ block: 'start' })
})
async function copy(id: string) {
  try {
    await navigator.clipboard.writeText(id)
    ElMessage.success('已复制工单编号')
  } catch {
    ElMessage.warning('浏览器未允许复制，请选中工单编号手动复制。')
  }
}
</script>

<template>
  <section class="wetask-inbox ux-surface" aria-label="WeTask 待办">
    <header>
      <h2 ref="heading" tabindex="-1" class="ux-section-title">WeTask 待办<template v-if="data"> · {{ data.matching ?? data.allTotal ?? data.total }}</template></h2>
      <button type="button" v-if="data && (data.reviews || reviewOnly)" class="team-link review-filter"
        :aria-pressed="reviewOnly" :disabled="loading" @click="emit('filter', !reviewOnly)">
        {{ reviewOnly ? '查看全部待办' : '成果待审核 · ' + data.reviews }}
      </button>
      <button type="button" class="team-link" :disabled="loading" @click="emit('refresh')">
        <RefreshCw :size="14"/>{{ failed || errors.length ? '重试' : '刷新' }} WeTask
      </button>
    </header>
    <p v-if="failed" role="alert" class="team-alert">无法读取 WeTask 待办，请稍后重试。</p>
    <template v-else-if="data">
      <p v-for="s in sourceErrors" :key="s.tenantId" role="alert" class="team-alert">{{ s.tenantName }} · {{ sourceIssue(s.state) }}</p>
      <div v-if="authErrors.length" class="team-alert">
        <p role="alert">部分待办暂时无法读取 · {{ authErrors.map(s => s.tenantName).join('、') }}</p>
        <DesktopAccounts :quiet="false" task-only embedded inbox/>
      </div>
      <WeTaskAutomatic :sources="data.sources" :loading="loading" @recheck="emit('recheck')"/>
      <p v-if="checking" role="status">正在同步 WeTask 待办…</p>
      <p v-if="reviewOnly && data.total" role="status">仅显示待审核成果 · {{ data.total }} 项</p>
      <p v-else-if="!checking && !data.total && !errors.length" role="status">
        {{ reviewOnly ? '暂无待审核成果。' : searching ? '没有匹配的其他 WeTask 待办。' : '暂无其他 WeTask 待办。' }}
      </p>
      <p v-else-if="data.total" class="ux-caption">已在团队待办中的任务不会重复显示。</p>
      <article v-for="item in items" :key="workKey(item)">
        <small class="ux-caption">{{ [item.tenantName, item.projectName || item.projectKey].filter(Boolean).join(' / ') }}</small>
        <h3 class="ux-section-title">
          <button class="work-title" type="button" aria-haspopup="dialog" @click="selected = workKey(item)">
            <span>{{ item.title }}</span><ChevronRight :size="16" aria-hidden="true"/>
          </button>
        </h3>
        <p v-if="item.automation" class="automation-label" :class="{ ready: item.automation.state === 'REVIEW' }">
          {{ automationLabel(item.automation) }}
          <template v-if="item.automation.state === 'MANUAL' && item.automation.reason"> · {{ item.automation.reason }}</template>
        </p>
        <div class="meta ux-caption">
          <span>{{ [item.status, item.priority, item.progress != null ? item.progress + '%' : ''].filter(Boolean).join(' · ') }}</span>
          <time v-if="item.dueAt" :datetime="item.dueAt">{{ dateTime(item.dueAt) }} 截止</time>
        </div>
        <div v-if="!item.url" class="meta">
          <span class="number ux-caption">{{ item.externalId }}</span>
          <button type="button" class="team-link" @click="copy(item.externalId)"><Copy :size="14"/>复制编号</button>
        </div>
      </article>
      <button v-if="compact && !reviewOnly && page === 1 && data.total > 2" type="button" class="team-link" @click="all = !all">
        {{ all ? '仅看前两项' : '查看全部 WeTask 待办' }}
      </button>
      <TeamPager v-if="!preview" :page="page" :size="weTaskPageSize" :total="data.total" @change="emit('change', $event)"/>
    </template>
    <p v-else-if="loading" role="status">正在读取 WeTask 待办…</p>
  </section>
  <WeTaskDetail v-if="active" :key="selected" :item="active" :project-id="projectId" :source="source" :loading="loading"
    :refreshed-at="source?.state === 'READY' ? source.asOf : undefined"
    @close="selected = ''" @refresh="emit('reload')" @recheck="emit('recheck')"/>
</template>

<style scoped>
.wetask-inbox { overflow-wrap: anywhere; padding-bottom: 12px; margin-bottom: 16px; border-bottom: 1px solid var(--line); }
header, .meta { display: flex; align-items: center; justify-content: space-between; gap: 4px 12px; flex-wrap: wrap; }
.team-link { min-height: 36px; }
.review-filter { border-radius: 7px; padding-inline: 9px; background: #eef5ff; }
.wetask-inbox .automation-label { margin: 0; color: #445b77; }
.automation-label.ready { color: #215fc8; font-weight: 600; }
.wetask-inbox button:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
article { display: grid; grid-template-columns: minmax(0,1fr); gap: 4px; padding: 12px 0; }
article + article { border-top: 1px solid var(--line); }
.work-title { display: grid; width: 100%; grid-template-columns: minmax(0, 1fr) 16px; gap: 4px;
  align-items: center; color: var(--el-color-primary); padding: 0; text-align: left; border: 0;
  background: transparent; min-height: 36px; cursor: pointer; overflow-wrap: anywhere; white-space: normal; }
.work-title:hover span { text-decoration: underline; }
.work-title:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
.number { user-select: all; }
.wetask-inbox p { margin: 6px 0; }
</style>
