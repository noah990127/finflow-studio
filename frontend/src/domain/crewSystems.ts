import { browserActions, missingBrowserPermission, validBrowserPage, validSystemRevision, type browserDevice } from './crewBrowser.ts'

export type CrewDevice = NonNullable<ReturnType<typeof browserDevice>>
export type SystemKind = 'WEB' | 'MINUTES' | 'WETASK'
export type SystemEntry = { name: string; purpose: string; kind: SystemKind; url: string; tools: string[] }
export type SavedSystem = SystemEntry & { id: string; version: number; active: boolean }
export type LearnedSkill = { id: string; label: string; systems: string[]; uses: number; steps: number; updatedAt: string }
export type CrewSystems = { revision: string; systems: SavedSystem[]; skills: LearnedSkill[] }

export const webExtras = browserActions.filter(action => action.key !== 'BROWSER_GOAL' && action.key !== 'BROWSER_INTERACT')
export const kinds = { WEB: '内网网站', MINUTES: '会议纪要', WETASK: 'WeTask' }

export function newSystem(kind: SystemKind, suggestion = ''): SystemEntry {
  if (kind === 'WEB') return {
    kind, name: '', purpose: '', url: validBrowserPage(suggestion, true) ? suggestion.trim() : '', tools: ['BROWSER_GOAL'],
  }
  return { kind, name: kinds[kind], tools: [kind], url: '',
    purpose: kind === 'MINUTES' ? '查阅本人可见的已发布会议纪要，核对决策、事实和风险' : '核对本人跨项目 WeTask 待办、进度和截止时间' }
}

const unsafeText = /:\/\/|www\.|[<>\x60\p{C}\p{Zl}\p{Zp}]|(?:token|password|secret|cookie|api[_-]?key)\b|[a-z\d_-]{32,}|密码|验证码|密钥|口令|绝密|禁止外传|仅限本人|私钥|authorization:|bearer\s|-----begin .*private/iu

export function systemIssue(entry: SystemEntry, library: CrewSystems, id?: string) {
  if (!validSystemRevision(library.revision)) return '请刷新系统列表。'
  if (id && !library.systems.some(s => s.id === id)) return '系统已变更，请重新选择。'
  if (!id && library.systems.length >= 32) return '最多可保存 32 个系统。'
  const others = library.systems.filter(s => s.id !== id)
  if (!entry.name.trim() || entry.name.length > 40) return '请填写简短的系统名称。'
  if (!entry.purpose.trim() || entry.purpose.length > 120) return '请说明什么任务需要它。'
  if (unsafeText.test(entry.name) || unsafeText.test(entry.purpose)) return '名称和用途请使用纯文字，不要包含网址、凭据或敏感内容。'
  if (others.some(s => s.name.toLowerCase() === entry.name.trim().toLowerCase())) return '已保存同名系统。'
  if (entry.kind === 'WEB') {
    if (!validBrowserPage(entry.url, true)) return '请粘贴完整 HTTPS 地址，去掉账号和查询参数。支持 #/ 路径。'
    if (others.some(s => s.url === entry.url.trim())) return '已保存这个网址。'
    const allowed: string[] = ['BROWSER_GOAL', ...webExtras.map(a => a.key)]
    if (!entry.tools.includes('BROWSER_GOAL') || new Set(entry.tools).size !== entry.tools.length ||
      entry.tools.some(t => !allowed.includes(t) || missingBrowserPermission(t, entry.tools))) return '请重新核对网页权限。'
  } else {
    if (others.some(s => s.kind === entry.kind)) return '已添加此来源，请编辑现有系统。'
    if (!['MINUTES', 'WETASK'].includes(entry.kind) || entry.url || entry.tools.length !== 1 ||
      entry.tools[0] !== entry.kind) return '请重新核对系统类型。'
  }
  return ''
}

// Send only the reviewed configuration and the current user's checked desktop.
// Ignore server-owned metadata (active, version) even when editing or renewing.
export function saveSystem(entry: SystemEntry, library: CrewSystems, device: CrewDevice, id?: string) {
  if (systemIssue(entry, library, id)) return
  return { revision: library.revision, confirmed: true, deviceId: device.deviceId, grantVersion: device.grantVersion,
    ...(id && { id }), name: entry.name.trim(), purpose: entry.purpose.trim(), kind: entry.kind,
    url: entry.url.trim(), tools: [...entry.tools] }
}

export function toolNames(system: SystemEntry) {
  if (system.kind !== 'WEB') return kinds[system.kind] + ' · 查询'
  return ['站内浏览', ...webExtras.filter(a => system.tools.includes(a.key)).map(a => a.name)].join('、')
}
