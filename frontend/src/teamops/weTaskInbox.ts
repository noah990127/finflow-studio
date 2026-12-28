import { ref, shallowRef } from 'vue'
import { inboxHint, type InboxPage } from './personal.ts'

type Source = {
  tenantId: string
  tenantName: string
  state: 'CHECKING' | 'READY' | 'LOGIN_REQUIRED' | 'MISMATCH' | 'UNAVAILABLE' | 'UNMAPPED'
  asOf: string | null
}
export type WeTaskItem = Pick<Source, 'tenantId' | 'tenantName'> & {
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
}
export type WeTaskInboxPage = { enabled: boolean; total: number; items: WeTaskItem[]; sources: Source[] }
type Read = (params: { page: number; size: number; refresh: boolean }) => Promise<WeTaskInboxPage>
export const weTaskPageSize = 20

export function weTaskHref(value: string) {
  try {
    const url = new URL(value)
    if (url.protocol === 'https:' && !url.username && !url.password) return url.href
  } catch { /* A missing or invalid link still allows copying the number. */ }
}

export function sourceIssue(state: Source['state']) {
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
  const extra = remote?.enabled ? remote.total : 0
  const total = (teamFailed ? 0 : (team?.counts.ALL ?? 0) + (team?.decisions?.total ?? 0)) + extra
  const hint = teamFailed ? '团队待办待重试'
    : remoteFailed || remote?.sources.some(s => sourceIssue(s.state)) ? 'WeTask 待重试'
      : (team && inboxHint(team)) || (extra ? 'WeTask ' + extra + ' 项'
        : remote?.sources.some(s => s.state === 'CHECKING') ? 'WeTask 同步中' : '')
  return { count: teamFailed && !total ? null : total, hint, enabled }
}

// The team revision token does not cover personal WeTask changes. Read independently,
// suspending the timer and invalidating pending responses on hide or account change.
export function useWeTaskInbox(read: Read) {
  const data = shallowRef<WeTaskInboxPage>()
  const page = ref(1)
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
  }

  async function load(next = page.value, refresh = false) {
    if (data.value?.enabled === false) return
    clearTimeout(timer)
    const token = ++epoch
    loading.value = true
    try {
      const result = await read({ page: next, size: weTaskPageSize, refresh })
      if (epoch !== token) return
      const last = Math.max(1, Math.ceil(result.total / weTaskPageSize))
      if (result.enabled && next > last) return load(last)
      page.value = next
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
          timer = setTimeout(() => load(), checking ? 2000 : 60_000)
        }
      }
    }
  }

  return { data, page, loading, failed, load, pause, reset }
}
