export const browserActions = [
  { key: 'BROWSER_DOWNLOAD', name: '下载指定资料' },
  { key: 'BROWSER_FORM', name: '填写表单' },
  { key: 'BROWSER_SUBMIT', name: '申请提交表单' },
  { key: 'BROWSER_INTERACT', name: '操作动态网页' },
  { key: 'BROWSER_UPLOAD', name: '上传本机文件' },
  { key: 'BROWSER_GOAL', name: '自主完成网页目标' },
] as const

export function dynamicBrowser(tools: string[]) {
  return tools.includes('BROWSER_GOAL') || tools.includes('BROWSER_INTERACT')
}

// A child permission must never imply consent for its parent. Use the same rule
// for the one-run request, the standing policy, and clearing dependent checkboxes.
export function missingBrowserPermission(key: string, tools: string[]) {
  return (key === 'BROWSER_SUBMIT' && !tools.includes('BROWSER_FORM')) ||
    (key === 'BROWSER_UPLOAD' && !dynamicBrowser(tools)) ||
    (key === 'BROWSER_INTERACT' && tools.includes('BROWSER_GOAL'))
}

export function needsBrowserPage(tools: string[]) {
  return tools.includes('BROWSER') || browserActions.some(action => tools.includes(action.key))
}

export type ToolGrant = { tools: string[]; browserUrl: string }

// Mirror WeTaskBrowserReader.validate on the *raw* URL. new URL() would silently
// normalize relative paths, encoded separators and control characters before review.
const pageAddress = /^https:\/\/([a-z0-9.-]+)(?::([0-9]+))?(\/[^#]*)?(?:#(.*))?$/i
const pageHost = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$/i
const unsafePath = /(?:^|\/)(?:logout|signout|auth|token|callback|password|confirm|submit|approve|delete|remove|revoke)(?:\/|\.|$)/i

function validPagePath(path: string) {
  return /^\/[a-z0-9_./~-]*$/i.test(path) && !path.includes('//') &&
    !path.split('/').some(s => s === '.' || s === '..') && !unsafePath.test(path)
}

// A client-side router can change pages without changing the pathname. The
// route itself must be explicit and passes exactly the same checks as a path.
export function validBrowserPage(value: string, interactive = false) {
  if (value.length > 1024) return false
  const match = pageAddress.exec(value.trim())
  if (!match) return false
  const [, host, port, path = '/', route] = match
  if (!host || host.length > 253 || !pageHost.test(host) || (port && (+port === 0 || +port > 65535))) return false
  return validPagePath(path) && (route === undefined || (interactive === true && validPagePath(route)))
}

export const browserInputLimit = 4500
export type BrowserGrant = { tenantId: string; deviceId: string; grantVersion: number; tools: string[]; url: string; confirmed: true }
type BrowserStatus = { mode: string; unified?: boolean; paired?: boolean; online?: boolean; tenant?: string; device?: string }
type Desktop = { id: string; state: string; online: boolean; name: string; grants?: { browser: boolean; version: number } | null }
type Organization = { id: string; name: string }

function validDevice(id: string, version: number) {
  return typeof id === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(id) &&
    Number.isSafeInteger(version) && version > 0 && version <= 2147483647
}

// The unified gateway and the signed-in user's device inventory must agree.
// Never select the first organization or infer a device from another permission.
export function browserDevice(status: BrowserStatus, organizations: Organization[], devices: Desktop[], scope?: string) {
  if (status.mode !== 'desktop' || status.unified !== true || status.paired !== true || status.online !== true ||
      !status.device || status.tenant !== 'personal') return
  // The device is personal even when working on a team task. Only the task
  // determines the catalog, never the browser gateway or a recent team.
  const org = organizations.find(o => o.id === (scope ?? 'personal'))
  const device = devices.find(d => d.id === status.device && d.online && d.state === 'ACTIVE' && d.grants?.browser === true)
  if (!org || !device?.grants || !validDevice(device.id, device.grants.version)) return
  return { tenantId: org.id, deviceId: device.id, grantVersion: device.grants.version, organization: org.name, device: device.name }
}

const browserTools = ['BROWSER', ...browserActions.map(a => a.key)]
export const systemMemory = 'BROWSER_MEMORY'
export function validSystemRevision(value: string) {
  return typeof value === 'string' && /^[a-f0-9]{64}$/.test(value)
}

// The two modes use different consent and never inherit a URL or permissions
// from each other. Keep independently selected WeTask data sources.
export function changeSystemMode(current: ToolGrant, revision?: string): ToolGrant {
  const tools = current.tools.filter(key => key !== systemMemory && !browserTools.includes(key))
  if (revision && validSystemRevision(revision)) {
    return { tools: [...tools, systemMemory], browserUrl: revision }
  }
  return { tools, browserUrl: '' }
}

// Only an explicit change of mode can grant autonomy. Drop all browser rights
// on a mode switch so the planner never inherits prior upload or submit consent.
export function changeGoalMode(current: ToolGrant, enabled: boolean, suggestion = ''): ToolGrant {
  const { tools } = changeSystemMode(current)
  const page = current.tools.includes(systemMemory) ? '' : current.browserUrl
  if (enabled) tools.push('BROWSER_GOAL')
  const prefill = enabled && !page && validBrowserPage(suggestion, true)
  return { tools, browserUrl: prefill ? suggestion.trim() : page }
}

export function browserGrant(input: BrowserGrant, scope?: string): BrowserGrant | undefined {
  if (typeof input?.tenantId !== 'string' || !input.tenantId.trim() || (scope && input.tenantId !== scope) || input.confirmed !== true ||
      !validDevice(input.deviceId, input.grantVersion) || !Array.isArray(input.tools) || !input.tools.length
      || typeof input.url !== 'string') return
  const memory = input.tools.includes(systemMemory)
  if (memory ? !validSystemRevision(input.url) : !validBrowserPage(input.url, dynamicBrowser(input.tools))) return
  const tools = memory ? [systemMemory] : browserTools.filter(key => input.tools.includes(key))
  if (tools.length !== input.tools.length || tools.some(t => missingBrowserPermission(t, tools))) return
  return { tenantId: input.tenantId, deviceId: input.deviceId, grantVersion: input.grantVersion, url: input.url.trim(), tools, confirmed: true }
}

// Suggestions affect only the initial disclosure, never the user's task text or permissions.
export function requestsBrowser(text: string) {
  const directive = /^(?:请|再|然后)?(?:点击|点开|单击|下一页|翻页|向[上下]滚动|(?:搜索|检索|等待|(?:下载|上传)(?:文件)?|(?:取消)?勾选|(?:搜索|填写|选择|输入)[ \t]+[^:：]{1,32})\s*[:：])/
  return text.split(/[\n，,。；;]/).some(line => directive.test(line.trimStart())) || /浏览器|网页|网站|门户|仪表盘|(?:查|访问|下载|读取|打开|操作).{0,16}(?:看板|页面)|填.{0,4}表单|提交表单|\b(?:browser|website|portal|dashboard|web ?page)\b|https:\/\//i.test(text)
}

// A single literal HTTPS entry can save a second paste. Reject embedded,
// ambiguous or parameterized URLs in full rather than guessing a safe prefix.
export function suggestedBrowserPage(task: string) {
  const [first, second] = task.matchAll(/https?:\/\/[^\s，。；、！？“”「」《》（）]+/gi)
  if (!first || second || (first.index && /[!-~]/.test(task[first.index - 1] ?? ''))) return ''
  return validBrowserPage(first[0]!, true) ? first[0]! : ''
}

// Copy-only examples. Use labels visible on the page, never a local path or a
// selector. Keep a potential submission last and out of all read-only examples.
export function browserExample(tools: string[]) {
  if (!dynamicBrowser(tools) || tools.some(t => missingBrowserPermission(t, tools))) return ''
  const steps: string[] = []
  const read = tools.includes('BROWSER')
  const form = tools.includes('BROWSER_FORM')
  const upload = tools.includes('BROWSER_UPLOAD')
  const download = tools.includes('BROWSER_DOWNLOAD')
  if (tools.includes('BROWSER_GOAL')) {
    const outcomes = ['从项目门户查清星云项目本周的延期原因']
    if (download) outcomes.push('下载两份资料（进度表和风险清单）')
    if (form) outcomes.push('填写周报草稿')
    if (upload) outcomes.push('上传我选定的两份佐证材料')
    if (tools.includes('BROWSER_SUBMIT')) outcomes.push('经我确认后提交周报')
    if (!form && !upload) outcomes.push('给我一份带依据的风险简报')
    return outcomes.join('，') + '。'
  }
  if (read || (!form && !upload && !download)) {
    steps.push('搜索：星云', '点击：项目列表', '下一页')
    if (read) steps.push('读取页面')
  }
  if (download) steps.push('下载文件：导出明细')
  if (form) steps.push('填写 项目名称：星云', '选择 阶段：验收', '勾选：已复核')
  if (upload) steps.push('上传文件：项目附件')
  if (tools.includes('BROWSER_SUBMIT')) steps.push('提交表单：保存')
  return steps.join('\n')
}

export function desktopConfirmation(tools?: string[]) {
  if (!Array.isArray(tools)) return ''
  if (tools.includes(systemMemory)) return 'AI 成员会按目标选用已授权系统。请保持桌面助手在线，重要操作仍需你确认。'
  if (tools.includes('BROWSER_UPLOAD')) return '请留意本机桌面助手。上传时需由你选择文件并确认目标网站，提交另需确认。'
  if (tools.includes('BROWSER_GOAL')) return 'AI 成员会根据网页变化调整操作。请保持本机助手在线，重要操作需你确认。'
  if (tools.includes('BROWSER_SUBMIT') || tools.includes('BROWSER_INTERACT')) return '请留意本机桌面助手，重要操作需要你在电脑上确认。'
  return ''
}
