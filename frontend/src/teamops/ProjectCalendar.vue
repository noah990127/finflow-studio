<script setup lang="ts">
import { onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { CalendarDays, Search } from 'lucide-vue-next'
import { get, write } from './api'
import { calendarCommand, type CalendarKind } from './connectors'
import { availableScopes, removeCalendarLink, type CalendarLink, type CalendarOption } from './projectConnections'
import { message } from './formSupport'
import { dateTime } from './labels'
import type { Project } from './types'

type Page<T> = { items: T[]; more: boolean }
const props = defineProps<{ tenant: string; project: Project; revision: number }>()
const emit = defineEmits<{ changed: [] }>()
const path = '/projects/' + encodeURIComponent(props.project.id) + '/calendar-bindings'
const links = shallowRef<Page<CalendarLink>>()
const options = shallowRef<Page<CalendarOption>>()
const removing = shallowRef<CalendarLink>()
const adding = ref(false)
const page = ref(1)
const choicesPage = ref(1)
const search = ref('')
const query = ref('')
const retry = ref(0)
const busy = ref(false)
const issue = ref('')
const receipt = ref('')
const actionIssue = ref('')
let mounted = true
onBeforeUnmount(() => { mounted = false })

watch([page, () => props.revision, retry], async ([p], old, invalidate) => {
  let active = true
  invalidate(() => { active = false })
  if (p !== old[0]) links.value = undefined
  issue.value = ''
  try {
    const result = await get<Page<CalendarLink>>(props.tenant, path, { page: p })
    if (!active) return
    if (p > 1 && !result.items.length) { page.value--; return }
    links.value = result
    const previous = removing.value
    if (previous && !result.items.some(l => l.targetId === previous.targetId && l.kind === previous.kind && l.version === previous.version))
      removing.value = undefined
  } catch (e) {
    if (active) { links.value = removing.value = undefined; issue.value = (e as { status?: number }).status === 403 ? '请核对项目管理权限和 Outlook 工号映射。' : message(e) }
  }
}, { immediate: true })
watch([adding, choicesPage, query, retry], async ([open, p, text], _, invalidate) => {
  let active = true
  invalidate(() => { active = false })
  options.value = undefined
  if (!open) return
  actionIssue.value = ''
  try {
    const result = await get<Page<CalendarOption>>(props.tenant, path + '/options', { page: p, search: text })
    if (active) options.value = result
  } catch (e) { if (active) actionIssue.value = message(e) }
})

function open() {
  removing.value = undefined
  receipt.value = actionIssue.value = search.value = query.value = ''
  choicesPage.value = 1
  adding.value = true
}
async function change(option?: CalendarOption, kind?: CalendarKind) {
  if (busy.value) return
  busy.value = true
  actionIssue.value = ''
  try {
    if (option && kind && availableScopes(option).includes(kind)) {
      await write(props.tenant, '/calendar-binding', calendarCommand(option.event, kind, props.project.id))
    } else if (!option && removing.value) {
      await write(props.tenant, path + '/clear', removeCalendarLink(removing.value))
    } else return
    if (!mounted) return
    receipt.value = option ? (kind === 'SERIES' ? '已关联整个周期' : '已关联本次日程') : '已解除日程关联'
    removing.value = undefined
    adding.value = false
    page.value = 1
    retry.value++
    emit('changed')
  } catch (e) {
    actionIssue.value = message(e)
    if (option) options.value = undefined
    removing.value = undefined
  } finally { busy.value = false }
}
</script>

<template>
  <section class="tf-stack calendar" aria-label="我的 Outlook 日程">
    <div class="tf-row tf-between">
      <h3 class="tf-row ux-section-title"><CalendarDays :size="17"/>我的 Outlook 日程</h3>
      <button v-if="links && project.status === 'ACTIVE'" class="tf-link" :disabled="busy" @click="open">选择日程</button>
    </div>
    <p v-if="issue || (!adding && actionIssue)" class="tf-error" role="alert">
      {{ issue || actionIssue }} <button class="tf-link" @click="actionIssue = ''; retry++">刷新日程</button>
    </p>
    <p v-else-if="!links" role="status">正在读取关联…</p>
    <p v-else-if="!links.items.length" class="tf-meta">可关联自己组织的单次日程或整个周期。</p>
    <span class="tf-meta" role="status">{{ !issue && !actionIssue ? receipt : '' }}</span>
    <div v-for="link in links?.items" :key="link.kind + ':' + link.targetId" class="tf-stack calendar">
      <div class="tf-row tf-between">
        <div class="summary">
          <strong>{{ link.title || '日程已取消' }}</strong>
          <p class="ux-caption">{{ link.kind === 'SERIES' ? '整个周期' : '仅本次' }} · {{ link.nextAt ? dateTime(link.nextAt) : '暂无后续场次' }}</p>
        </div>
        <button v-if="removing?.kind !== link.kind || removing.targetId !== link.targetId"
          class="tf-link" :disabled="busy" @click="receipt = ''; removing = link">解除关联</button>
      </div>
      <template v-if="removing?.kind === link.kind && removing.targetId === link.targetId">
        <p>{{ link.kind === 'SERIES' ? '解除整个周期？单独关联的场次不受影响。' : '解除本次设置？有周期设置时将恢复周期关联。' }}已有纪要和任务会保留。</p>
        <div class="tf-buttons">
          <button class="tf-btn" :disabled="busy" @click="removing = undefined">取消</button>
          <button class="tf-btn danger" :disabled="busy" @click="change()">确认解除</button>
        </div>
      </template>
    </div>
    <div v-if="links && (page > 1 || links.more)" class="tf-buttons">
      <button class="tf-link" :disabled="busy || page <= 1" @click="page--">上一页</button>
      <span>第 {{ page }} 页</span>
      <button class="tf-link" :disabled="busy || !links.more" @click="page++">下一页</button>
    </div>
  </section>
  <el-dialog v-if="adding" :model-value="true" append-to-body title="选择 Outlook 日程" width="min(560px,94vw)" align-center
    :close-on-click-modal="false" :show-close="!busy" :before-close="() => { if (!busy) adding = false }">
    <div class="tf-form ux-surface tf-stack picker">
      <p>关联到「{{ project.name }}」。仅本次优先于整个周期。已有设置可在会议页调整。</p>
      <form class="tf-row" @submit.prevent="choicesPage = 1; query = search.trim(); retry++">
        <input v-model="search" class="tf-input summary" placeholder="搜索我组织的日程" aria-label="日程标题" maxlength="200" :disabled="busy"/>
        <button class="tf-btn" :disabled="busy"><Search :size="16"/>搜索</button>
      </form>
      <p v-if="actionIssue" role="alert" class="tf-error">{{ actionIssue }} <button class="tf-link" @click="retry++">重新读取</button></p>
      <p v-else-if="!options" role="status">正在查找日程…</p>
      <p v-else-if="!options.items.length" class="tf-meta">暂无匹配的未结束日程，请核对标题和日历同步情况。</p>
      <div v-for="item in options?.items" :key="item.event.externalId" class="tf-row tf-between tf-section">
        <div class="summary">
          <strong>{{ item.event.title }}</strong>
          <p class="ux-caption">{{ dateTime(item.event.startsAt) }} <template v-if="item.event.seriesId"> · 周期会议</template></p>
          <p v-if="item.event.binding" class="tf-meta">{{ item.event.binding === 'SERIES' ? '周期已关联' : '本次已关联' }}{{ item.event.projectId === project.id ? '本项目' : '其他项目' }}</p>
        </div>
        <div class="tf-row">
          <button v-for="kind in availableScopes(item)" :key="kind" class="tf-btn" :disabled="busy" @click="change(item, kind)">
            {{ kind === 'SERIES' ? '关联整个周期' : '关联本次' }}
          </button>
        </div>
      </div>
      <div v-if="options && (choicesPage > 1 || options.more)" class="tf-buttons">
        <button class="tf-link" :disabled="busy || choicesPage <= 1" @click="choicesPage--">上一页</button>
        <span>第 {{ choicesPage }} 页</span>
        <button class="tf-link" :disabled="busy || !options.more" @click="choicesPage++">下一页</button>
      </div>
    </div>
  </el-dialog>
</template>

<style scoped>
.calendar { gap: 8px; }
.calendar span[role=status]:empty { display: none; }
.summary { flex: 1 1 170px; min-width: 0; }
.picker { max-height: 68dvh; overflow: auto; padding: 3px; }
</style>
