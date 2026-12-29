type Option = { id: string; name: string }

export type MeetingOperation = {
  state: 'NONE' | 'CHOOSE' | 'WAITING' | 'READY' | 'BLOCKED'
  kind: 'BIND' | 'BIND_ENABLE' | 'ENABLE' | 'PAUSE' | 'UNBIND' | ''
  title: string; message: string; summary: string[]
  devices: Option[]; projects: Option[]; choices: (Option & { series: boolean })[]
  deviceId: string; chosenProjectId: string; choiceId: string; date: string
  scope: 'SERIES' | 'OCCURRENCE' | ''
  allowModel: boolean; autoAssign: boolean; assignmentAvailable: boolean
  requestId: string; previewId: string; expiresAt?: string
}

export type MeetingChange = Partial<Pick<MeetingOperation,
  'deviceId' | 'chosenProjectId' | 'choiceId' | 'date' | 'scope' | 'allowModel' | 'autoAssign'>> & { load?: boolean }

// A meeting invitation may contain a password. Only equality hints leave the
// browser. Never navigate to, fetch, or forward the URL to a model.
const invitation = /(?:https?|welink|cloudlink):\/\/[^\s<>「」《》“”"'()（）【】,，。；！、？\p{Script=Han}]+/giu
const reference = /〔会议链接(?:\/[0-9a-f]{64}){0,2}〕/g
const number = /(?:会议号(?:码)?|会议ID|会议编号|会议码|入会码)\s*[:：]?\s*([0-9]{5,24})(?!\d)/gi
const meetingContext = /会议|[例周月晨早晚站日场次]会|会后|纪要|开完会|入会|周期会|welink|cloudlink|[?&#](?:meeting|conf|series)|\/(?:meeting|join|j|conf|meetings)\//i
export function hideInvitation(text: string) {
  if (!meetingContext.test(text)) return text
  return text.replace(invitation, '会议链接').replace(reference, '会议链接').replace(number, '会议链接')
}

async function digest(text: string) {
  const bytes = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text))
  return Array.from(new Uint8Array(bytes), b => b.toString(16).padStart(2, '0')).join('')
}
async function linkToken(url: string) {
  if (!globalThis.crypto?.subtle) return '〔会议链接〕'
  const ids = new Set<string>()
  const parts = /(?:[?&#](?:meeting_?(?:id|no|number|code)|conf(?:erence)?_?(?:id|no)|series_?id|meetingnum|accesscode|joincode)=|\/(?:meeting|join|j|conf|meetings)\/)([^?&#/]+)/gi
  for (const match of url.slice(url.indexOf('://') + 3).matchAll(parts)) {
    try {
      const id = decodeURIComponent(match[1]!.replace(/\+/g, ' '))
      if (/^[A-Za-z0-9_.:@-]{1,128}$/.test(id) && !/^(join|meeting|detail|index|open)$/i.test(id)) ids.add(id)
    } catch { /* A malformed id can only use the exact link digest. */ }
  }
  const id = ids.size === 1 ? '/' + await digest('SERIES\n' + [...ids][0]) : ''
  return '〔会议链接/' + await digest('JOIN\n' + url) + id + '〕'
}
export async function protectInvitation(text: string) {
  if (!meetingContext.test(text)) return text
  const tokens = await Promise.all(Array.from(text.matchAll(invitation), m => linkToken(m[0])))
  let pos = 0
  const protectedText = text.replace(invitation, () => tokens[pos++]!)
  const numbers = await Promise.all(Array.from(protectedText.matchAll(number), async m =>
    globalThis.crypto?.subtle
      ? '〔会议链接/' + await digest('NUMBER\n' + m[1]) + '/' + await digest('SERIES\n' + m[1]) + '〕'
      : '〔会议链接〕'))
  let index = 0
  return protectedText.replace(number, () => numbers[index++]!)
}

// A routing hint only. The server interprets the original utterance and checks every option.
export function meetingOperationRequest(input: string) {
  const q = hideInvitation(input).normalize('NFKC').replace(/「[^」]+」|《[^》]+》|“[^”]+”|"[^"]+"|'[^']+'/g, '「」').replace(/\s+/g, '')
  if (!q || q.startsWith('@') || /如何|怎么|为何|为什么|是否|哪|能否|可以|不|别|无需|已绑定|未绑定|已关联|未关联|查询|查看|看看|列出|解释|示例|步骤|说明|教程|代码|如果|比如|(?:绑定|关联|解绑)的|outlook|wetask|会议群|群聊|[?吗呢]/i.test(q)) return false
  if (!/会议|[例周月晨早晚站日场次]会|会后|(?<!我)会(?=的?(?:到|至|与|绑定|关联|解绑|开启|启用|暂停|关闭|开自动|关自动|自动|并|[。!]*$))|纪要|周期|系列|「」/.test(q)) return false
  return /绑定|关联|解绑/.test(q) ||
    /(?:挂到|归到|归入|连到|接到|接入).*项目.*(?:会后|开完会|每次|自动|纪要|下发)/.test(q) ||
    /(?:开完会|每次|会后|会议结束后).*(?:发纪要|生成纪要|派单|下发|分配任务)/.test(q) ||
    /(?:开|启动|启用|恢复|暂停|关|停用|停止).*(?:自动|模型|AI)/i.test(q)
}

// Only server-issued previews can be presented for a write, including on the NDJSON path.
export function checkedOperation(plan: MeetingOperation): MeetingOperation {
  if (!plan || !['NONE','CHOOSE','WAITING','READY','BLOCKED'].includes(plan.state)
    || typeof plan.message !== 'string' || !Array.isArray(plan.summary) || !Array.isArray(plan.devices)
    || !Array.isArray(plan.projects) || !Array.isArray(plan.choices)
    || (plan.state !== 'NONE' && (!plan.requestId || !['BIND','BIND_ENABLE','ENABLE','PAUSE','UNBIND'].includes(plan.kind)))
    || (plan.state === 'READY' && (!plan.previewId || !plan.summary.length || !plan.scope
      || !plan.choices.some(item => item.id === plan.choiceId)
      || !plan.devices.some(item => item.id === plan.deviceId)
      || !plan.projects.some(item => item.id === plan.chosenProjectId)
      || (plan.autoAssign && !plan.assignmentAvailable)))) {
    throw new Error('无法核对会议操作，请重新发起。')
  }
  return plan
}

export function bindsMeeting(plan: MeetingOperation) {
  return plan.kind === 'BIND' || plan.kind === 'BIND_ENABLE'
}
export function enablesAutomation(plan: MeetingOperation) {
  return plan.kind === 'ENABLE' || plan.kind === 'BIND_ENABLE'
}

// Keep the chat filters fixed throughout clarification. Do not echo titles, summary, or preview data.
export function prepareMeeting(question: string, filters: Record<string,string>, plan?: MeetingOperation, change: MeetingChange = {}) {
  const { projectId, unitId, owner, mine } = filters
  const base = { question, projectId, unitId, owner, mine: mine === 'true' }
  if (!plan) return base
  const bind = bindsMeeting(plan)
  const selection = { ...plan, ...change }
  const reload = bind && (change.load || !!change.date || !!change.deviceId)
  const resetChoice = reload || !!change.deviceId || (!bind && !!change.chosenProjectId)
  // A different binding may already have its own grants. Let the server resolve those first.
  const sameBinding = plan.state !== 'WAITING' && plan.deviceId && plan.chosenProjectId && plan.choiceId &&
    !resetChoice && !change.chosenProjectId && !change.choiceId && !change.scope
  const grants = sameBinding ? selection : change
  return {
    ...base, requestId: plan.requestId, deviceId: selection.deviceId || undefined,
    chosenProjectId: selection.chosenProjectId || undefined,
    choiceId: resetChoice ? undefined : selection.choiceId || undefined,
    date: bind && selection.date || undefined,
    scope: plan.kind === 'UNBIND' ? undefined : selection.scope || undefined,
    load: reload || undefined,
    ...(enablesAutomation(plan) ? { allowModel: grants.allowModel, autoAssign: grants.autoAssign } : {}),
  }
}
