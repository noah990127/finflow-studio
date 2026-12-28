export const browserActions = [
  { key: 'BROWSER_DOWNLOAD', name: '下载指定资料' },
  { key: 'BROWSER_FORM', name: '填写表单' },
  { key: 'BROWSER_SUBMIT', name: '申请提交表单' },
] as const
export function needsBrowserPage(tools: string[]) {
  return tools.includes('BROWSER') || browserActions.some(action => tools.includes(action.key))
}

export type ToolGrant = { tools: string[]; browserUrl: string }

// Mirror WeTaskBrowserReader.validate on the *raw* URL. new URL() would silently
// normalize relative paths, encoded separators and control characters before review.
const pageAddress = /^https:\/\/([a-z0-9.-]+)(?::([0-9]+))?(\/[a-z0-9_./~-]*)?$/i
const pageHost = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$/i
const unsafePath = /(?:^|\/)(?:logout|signout|auth|token|callback|password|confirm|submit|approve|delete|remove|revoke)(?:\/|\.|$)/i

export function validBrowserPage(value: string) {
  if (value.length > 1024) return false
  const match = pageAddress.exec(value.trim())
  if (!match) return false
  const [, host, port, path = '/'] = match
  if (!host || host.length > 253 || !pageHost.test(host) || (port && (+port === 0 || +port > 65535))) return false
  return !path.includes('//') && !path.split('/').some(s => s === '.' || s === '..') && !unsafePath.test(path)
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
      !status.device || !status.tenant || (scope && scope !== status.tenant)) return
  const org = organizations.find(o => o.id === status.tenant)
  const device = devices.find(d => d.id === status.device && d.online && d.state === 'ACTIVE' && d.grants?.browser === true)
  if (!org || !device?.grants || !validDevice(device.id, device.grants.version)) return
  return { tenantId: org.id, deviceId: device.id, grantVersion: device.grants.version, organization: org.name, device: device.name }
}

const browserTools = ['BROWSER', ...browserActions.map(a => a.key)]
export function browserGrant(input: BrowserGrant, scope?: string): BrowserGrant | undefined {
  if (typeof input?.tenantId !== 'string' || !input.tenantId.trim() || (scope && input.tenantId !== scope) || input.confirmed !== true ||
      !validDevice(input.deviceId, input.grantVersion) || !Array.isArray(input.tools) || !input.tools.length || typeof input.url !== 'string' || !validBrowserPage(input.url)) return
  const tools = browserTools.filter(key => input.tools.includes(key))
  if (tools.length !== input.tools.length || (tools.includes('BROWSER_SUBMIT') && !tools.includes('BROWSER_FORM'))) return
  return { tenantId: input.tenantId, deviceId: input.deviceId, grantVersion: input.grantVersion, url: input.url.trim(), tools, confirmed: true }
}

export function requestsBrowser(text: string) {
  return /浏览器|网页|网站|(?:查|访问|下载|读取|打开|操作).{0,16}(?:看板|页面)|填.{0,4}表单|提交表单|\bbrowser\b|https:\/\//i.test(text)
}
