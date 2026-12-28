<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Copy, ExternalLink, RefreshCw } from 'lucide-vue-next'
import { ElMessage } from 'element-plus'
import { dateTime } from './labels'
import { sourceIssue, weTaskHref, weTaskPageSize, type WeTaskInboxPage } from './weTaskInbox'
import TeamPager from './TeamPager.vue'

const props = defineProps<{
  data?: WeTaskInboxPage; loading: boolean; failed: boolean; page: number; compact: boolean
}>()
const emit = defineEmits<{ change: [page: number]; refresh: [] }>()
const heading = ref<HTMLHeadingElement>()
const all = ref(false)
const preview = computed(() => props.compact && props.page === 1 && !all.value)
const items = computed(() => {
  const rows = props.data?.items ?? []
  return (preview.value ? rows.slice(0, 2) : rows).map(row => ({ ...row, href: weTaskHref(row.url) }))
})
const checking = computed(() => props.data?.sources.some(s => s.state === 'CHECKING'))
const errors = computed(() => props.data?.sources.filter(s => sourceIssue(s.state)) ?? [])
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
      <h2 ref="heading" tabindex="-1" class="ux-section-title">WeTask 待办<template v-if="data"> · {{ data.total }}</template></h2>
      <button type="button" class="team-link" :disabled="loading" @click="emit('refresh')">
        <RefreshCw :size="14"/>{{ failed || errors.length ? '重试' : '刷新' }} WeTask
      </button>
    </header>
    <p v-if="failed" role="alert" class="team-alert">无法读取 WeTask 待办，请稍后重试。</p>
    <template v-else-if="data">
      <p v-for="s in errors" :key="s.tenantId" role="alert" class="team-alert">{{ s.tenantName }} · {{ sourceIssue(s.state) }}</p>
      <p v-if="checking" role="status">正在同步 WeTask 待办…</p>
      <p v-else-if="!data.total && !errors.length" role="status">暂无其他 WeTask 待办。</p>
      <p v-if="data.total" class="ux-caption">已在团队待办中的任务不会重复显示。</p>
      <article v-for="item in items" :key="JSON.stringify([item.tenantId, item.projectKey, item.externalId])">
        <small class="ux-caption">{{ [item.tenantName, item.projectName || item.projectKey].filter(Boolean).join(' / ') }}</small>
        <h3 class="ux-section-title">
          <a v-if="item.href" :href="item.href" target="_blank" rel="noopener noreferrer">
            {{ item.title }} <ExternalLink :size="14" aria-label="在新窗口打开 WeTask"/>
          </a>
          <template v-else>{{ item.title }}</template>
        </h3>
        <div class="meta ux-caption">
          <span>{{ [item.status, item.priority, item.progress != null ? item.progress + '%' : ''].filter(Boolean).join(' · ') }}</span>
          <time v-if="item.dueAt" :datetime="item.dueAt">{{ dateTime(item.dueAt) }} 截止</time>
        </div>
        <div v-if="!item.href" class="meta">
          <span class="number ux-caption">{{ item.externalId }}</span>
          <button type="button" class="team-link" @click="copy(item.externalId)"><Copy :size="14"/>复制编号</button>
        </div>
      </article>
      <button v-if="compact && page === 1 && data.total > 2" type="button" class="team-link" @click="all = !all">
        {{ all ? '仅看前两项' : '查看全部 WeTask 待办' }}
      </button>
      <TeamPager v-if="!preview" :page="page" :size="weTaskPageSize" :total="data.total" @change="emit('change', $event)"/>
    </template>
    <p v-else-if="loading" role="status">正在读取 WeTask 待办…</p>
  </section>
</template>

<style scoped>
.wetask-inbox { overflow-wrap: anywhere; padding-bottom: 12px; margin-bottom: 16px; border-bottom: 1px solid var(--line); }
header, .meta { display: flex; align-items: center; justify-content: space-between; gap: 4px 12px; flex-wrap: wrap; }
.team-link { min-height: 36px; }
article { display: grid; grid-template-columns: minmax(0,1fr); gap: 4px; padding: 12px 0; }
article + article { border-top: 1px solid var(--line); }
a { color: var(--el-color-primary); text-decoration: none; }
a:hover { text-decoration: underline; }
.number { user-select: all; }
.wetask-inbox p { margin: 6px 0; }
</style>
