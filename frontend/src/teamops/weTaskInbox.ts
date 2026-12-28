import { ref, shallowRef } from 'vue'
import { inboxHint, type InboxPage } from './personal.ts'

export type WeTaskSource = {
  tenantId: string
  tenantName: string
  state: 'CHECKING' | 'READY' | 'LOGIN_REQUIRED' | 'MISMATCH' | 'UNAVAILABLE' | 'UNMAPPED'
  asOf: string | null
  automatic?: boolean
  memberCount?: number
}
export type WeTaskAutomation = {
  state: 'ROUTING' | 'QUEUED' | 'RUNNING' | 'REVIEW' | 'MANUAL' | 'STOPPED' | 'SUBMITTING' | 'SUBMITTED'
  memberName: string
  reason: string
  sessionId?: string
  runId?: string
}
export type WeTaskItem = Pick<WeTaskSource, 'tenantId' | 'tenantName'> & {
  externalId: string
  projectKey: string
  projectName: string
  title: string
  status: string
  priority: string
  dueAt: string | null
  progress: number | null
  url: string
  description?: string
  version: number
  actions?: string[]
  automation?: WeTaskAutomation
}
export type WeTaskInboxPage = {
  enabled: boolean; total: number; items: WeTaskItem[]; sources: WeTaskSource[]
  reviews?: number; allTotal?: number
}
type Read = (params: { page: number; size: number; refresh: boolean; reviewOnly?: true }) => Promise<WeTaskInboxPage>
export const weTaskPageSize = 20

export function weTaskHref(value: string) {
  try {
    const url = new URL(value)
    if (url.protocol === 'https:' && !url.username && !url.password) return url.href
  } catch { /* A missing or invalid link still allows copying the number. */ }
}

export function sourceIssue(state: WeTaskSource['state']) {
  switch (state) {
    case 'READY': case 'CHECKING': return ''
    case 'LOGIN_REQUIRED': return '请重新登录本人 WeTask 账号后重试。'
    case 'MISMATCH': return 'WeTask 账号与本人不符，请切换账号后重试。'
    case 'UNMAPPED': return '请联系管理员核对本人工号映射后重试。'
    default: return '暂时无法读取，请稍后重试。'
  }
}

// The server excludes linked tasks already in this employee's team inbox, across all pages.
// Only expose the combined count and a short category outside the private drawer.
export function inboxBadge(team: InboxPage | undefined, teamFailed: boolean, remote: WeTaskInboxPage | undefined, remoteFailed: boolean) {
  const enabled = !!remote?.enabled || remoteFailed
  const extra = remote?.enabled ? remote.allTotal ?? remote.total : 0
  const total = (teamFailed ? 0 : (team?.counts.ALL ?? 0) + (team?.decisions?.total ?? 0)) + extra
  const hint = teamFailed ? '团队待办待重试'
    : remoteFailed || remote?.sources.some(s => sourceIssue(s.state)) ? 'WeTask 待重试'
      : remote?.enabled && remote.reviews ? 'AI 成果待审核 ' + remote.reviews + ' 项'
      : (team && inboxHint(team)) || (extra ? 'WeTask ' + extra + ' 项'
        : remote?.sources.some(s => s.state === 'CHECKING') ? 'WeTask 同步中' : '')
  return { count: teamFailed && !total ? null : total, hint, enabled }
}

// The team revision token does not cover personal WeTask changes. Read independently,
// suspending the timer and invalidating pending responses on hide or account change.
export function useWeTaskInbox(read: Read, visible: () => boolean = () => true) {
  const data = shallowRef<WeTaskInboxPage>()
  const page = ref(1)
  const reviewOnly = ref(false)
  const loading = ref(false)
  const failed = ref(false)
  let timer: ReturnType<typeof setTimeout>
  let epoch = 0

  function pause() {
    ++epoch
    clearTimeout(timer)
    loading.value = false
  }

  function reset() {
    pause()
    data.value = undefined
    failed.value = false
    page.value = 1
    reviewOnly.value = false
  }

  async function load(next = page.value, refresh = false, only = reviewOnly.value) {
    if (data.value?.enabled === false) return
    clearTimeout(timer)
    const token = ++epoch
    loading.value = true
    try {
      const result = await read({ page: next, size: weTaskPageSize, refresh, ...(only && { reviewOnly: true as const }) })
      if (epoch !== token) return
      const last = Math.max(1, Math.ceil(result.total / weTaskPageSize))
      if (result.enabled && next > last) return load(last, false, only)
      page.value = next
      reviewOnly.value = only
      data.value = result
      failed.value = false
    } catch (error) {
      if (epoch !== token) return
      // Older deployments do not have a personal WeTask feed.
      failed.value = ![404, 405].includes((error as { status?: number }).status ?? 0)
      data.value = failed.value ? undefined : { enabled: false, total: 0, items: [], sources: [] }
    } finally {
      if (epoch === token) {
        loading.value = false
        if (failed.value || data.value?.enabled) {
          const checking = data.value?.sources.some(s => s.state === 'CHECKING')
          // Keep background badge traffic low. Read the in-flight milestones from Studio's
          // snapshot while the user is looking at the feed, without forcing upstream reads.
          const busy = visible() && data.value?.items.some(item => automationBusy(item.automation))
          const enabled = visible() && data.value?.sources.some(s => s.automatic)
          timer = setTimeout(() => load(), checking ? 2000 : busy ? 5000 : enabled ? 15_000 : 60_000)
        }
      }
    }
  }

  return { data, page, reviewOnly, loading, failed, load, pause, reset }
}

export function automationBusy(auto?: WeTaskAutomation) {
  return !!auto && ['ROUTING', 'QUEUED', 'RUNNING', 'SUBMITTING'].includes(auto.state)
}

export function automationLabel(auto: WeTaskAutomation) {
  const state = {
    ROUTING: '正在匹配 AI 成员', QUEUED: '等待执行', RUNNING: '正在执行', REVIEW: '成果待审核',
    MANUAL: '需手动处理', STOPPED: '已转手动', SUBMITTING: '正在提交成果', SUBMITTED: '成果已同步',
  }[auto.state]
  return [auto.memberName, state].filter(Boolean).join(' · ')
}

export function automationChoice(source: WeTaskSource) {
  if (!source.tenantId || typeof source.automatic !== 'boolean') return
  // Pausing must remain available after a member is deleted or the provider disconnects.
  if (!source.automatic && (!source.memberCount || source.memberCount < 1 || sourceIssue(source.state))) return
  return { tenantId: source.tenantId, enabled: !source.automatic, confirmed: true }
}
