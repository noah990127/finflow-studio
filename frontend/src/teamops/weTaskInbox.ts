import { ref, shallowRef } from 'vue'
import { crewFormat } from '../domain/agentCrewRun.ts'
import { browserActions, dynamicBrowser, missingBrowserPermission, needsBrowserPage, validBrowserPage, systemMemory, validSystemRevision, type ToolGrant } from '../domain/crewBrowser.ts'
export { validBrowserPage } from '../domain/crewBrowser.ts'
import { inboxHint, type InboxPage } from './personal.ts'

export type WeTaskSource = {
  tenantId: string
  tenantName: string
  state: 'CHECKING' | 'READY' | 'LOGIN_REQUIRED' | 'MISMATCH' | 'UNAVAILABLE' | 'UNMAPPED'
  asOf: string | null
  automatic?: boolean
  memberCount?: number
  tools?: string[]
  browserUrl?: string
  grantRevision?: string
}
export type WeTaskAutomation = {
  state: 'ROUTING' | 'GATHERING' | 'QUEUED' | 'RUNNING' | 'REVIEW' | 'MANUAL' | 'STOPPED' | 'SUBMITTING' | 'SUBMITTED'
  memberName: string
  reason: string
  format?: string
  formats?: string[]
  sources?: string[]
  retryable?: boolean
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
  reviews?: number; allTotal?: number; matching?: number; allReviews?: number
}
type Read = (params: { page: number; size: number; refresh: boolean; reviewOnly?: true; keyword?: string }) => Promise<WeTaskInboxPage>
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
  const counts = team?.allCounts ?? team?.counts
  const decisions = team?.decisions?.allTotal ?? team?.decisions?.total ?? 0
  const reviews = remote?.allReviews ?? remote?.reviews
  const canvas = team?.canvasReviews ?? 0
  const total = (teamFailed ? 0 : (counts?.ALL ?? 0) + decisions + canvas) + extra
  const hint = teamFailed ? '团队待办待重试'
    : remoteFailed || remote?.sources.some(s => sourceIssue(s.state)) ? 'WeTask 待重试'
      : remote?.enabled && reviews ? 'AI 成果待审核 ' + reviews + ' 项'
      : canvas ? '画布评审 ' + canvas + ' 项'
      : (counts && inboxHint({ counts, decisions:{ total:decisions,items:[] } })) || (extra ? 'WeTask ' + extra + ' 项'
        : remote?.sources.some(s => s.state === 'CHECKING') ? 'WeTask 同步中' : '')
  return { count: teamFailed && !total ? null : total, hint, enabled }
}

// The team revision token does not cover personal WeTask changes. Read independently,
// suspending the timer and invalidating pending responses on hide or account change.
export function useWeTaskInbox(read: Read, visible: () => boolean = () => true) {
  const data = shallowRef<WeTaskInboxPage>()
  const page = ref(1)
  const reviewOnly = ref(false)
  const keyword = ref('')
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
    keyword.value = ''
  }

  // Retry a previously disabled connector on a deliberate drawer open, never
  // in background loops on deployments which have no WeTask endpoint.
  function open(term = '') {
    reset()
    return load(1,false,false,term)
  }

  async function load(next = page.value, refresh = false, only = reviewOnly.value, term = keyword.value) {
    if (data.value?.enabled === false && !refresh) {
      keyword.value = term
      return
    }
    clearTimeout(timer)
    const token = ++epoch
    if (term !== keyword.value || next !== page.value || only !== reviewOnly.value) {
      data.value = undefined
      failed.value = false
      keyword.value = term
      page.value = next
      reviewOnly.value = only
    }
    loading.value = true
    try {
      const result = await read({ page: next, size: weTaskPageSize, refresh, ...(only && { reviewOnly: true as const }),
        ...(term && { keyword:term }) })
      if (epoch !== token) return
      if (term && result.enabled && result.matching === undefined) throw new Error('当前版本不支持搜索')
      const last = Math.max(1, Math.ceil(result.total / weTaskPageSize))
      if (result.enabled && next > last) return load(last, false, only, term)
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

  return { data, page, reviewOnly, keyword, loading, failed, load, open, pause, reset }
}

export function automationBusy(auto?: WeTaskAutomation) {
  return !!auto && ['ROUTING', 'GATHERING', 'QUEUED', 'RUNNING', 'SUBMITTING'].includes(auto.state)
}

export function automationLabel(auto: WeTaskAutomation) {
  const state = {
    ROUTING: '正在匹配 AI 成员', GATHERING: '正在查找所需资料', QUEUED: '等待执行', RUNNING: '正在执行', REVIEW: '成果待审核',
    MANUAL: '需手动处理', STOPPED: '已转手动', SUBMITTING: '正在提交成果', SUBMITTED: '成果已同步',
  }[auto.state]
  const formats = Array.isArray(auto.formats) && auto.formats.length ? auto.formats : [auto.format]
  const labels = [...new Set(formats.map(crewFormat).filter(Boolean))]
  return [auto.memberName, state, labels.join('、')].filter(Boolean).join(' · ')
}

export const readTools = [
  { key: 'MINUTES', name: '会议纪要' },
  { key: 'MAIL', name: '我的 Outlook 邮件' },
  { key: 'WETASK', name: '同项目的其他 WeTask 工单' },
] as const
const weTaskTools = [...readTools, { key: 'BROWSER', name: '本机浏览器指定页面' }, ...browserActions,
  { key: systemMemory, name: '按目标选择常用系统' }]

// Unknown codes (including payload text) are never displayed as a source or sent back as grants.
export function grantedTools(tools?: string[]) {
  return weTaskTools.filter(({ key }) => Array.isArray(tools) && tools.includes(key))
}

export function readGrant(source: WeTaskSource): ToolGrant {
  const tools = grantedTools(source.automatic ? source.tools : []).map(tool => tool.key)
  return { tools, browserUrl: needsBrowserPage(tools) || tools.includes(systemMemory) ? source.browserUrl ?? '' : '' }
}

export type AutomationCommand = { tenantId: string; enabled: boolean; confirmed: true; tools?: string[]; browserUrl?: string; grantRevision?: string }

export function supportsToolGrants(source: WeTaskSource) {
  return Array.isArray(source.tools) && typeof source.grantRevision === 'string' && /^[a-f0-9]{64}$/.test(source.grantRevision)
}

// Explicit per-organization settings. Never turn all sources on when the server omits the grant fields.
export function grantCommand(source: WeTaskSource, grant: ToolGrant): AutomationCommand | undefined {
  if (!source.tenantId || typeof source.automatic !== 'boolean' || !Array.isArray(source.tools)
      || !source.memberCount || source.memberCount < 1 || sourceIssue(source.state)) return
  const tools = grantedTools(grant.tools).map(t => t.key)
  const versioned = supportsToolGrants(source)
  if (!versioned && (tools.length || source.tools.length || source.grantRevision !== undefined)) return
  if (tools.length !== grant.tools.length) return
  if (tools.some(t => missingBrowserPermission(t, tools))) return
  const needsUrl = needsBrowserPage(tools)
  const memory = tools.includes(systemMemory)
  if (memory && (needsUrl || !validSystemRevision(grant.browserUrl))) return
  const browserUrl = memory ? grant.browserUrl : needsUrl ? grant.browserUrl.trim() : ''
  if (needsUrl && !validBrowserPage(browserUrl, dynamicBrowser(tools))) return
  return { tenantId: source.tenantId, enabled: true, confirmed: true, tools,
    ...(versioned && { grantRevision: source.grantRevision }), ...(browserUrl && { browserUrl }) }
}

export function automationChoice(source: WeTaskSource): AutomationCommand | undefined {
  if (!source.tenantId || typeof source.automatic !== 'boolean') return
  // Pausing must remain available after a member is deleted or the provider disconnects.
  if (!source.automatic && (!source.memberCount || source.memberCount < 1 || sourceIssue(source.state))) return
  return { tenantId: source.tenantId, enabled: !source.automatic, confirmed: true }
}
