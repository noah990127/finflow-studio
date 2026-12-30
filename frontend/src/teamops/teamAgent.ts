import { reportIntent } from './workReport.ts'
import { meetingLookup, myWeTaskLookup, workQuestion, teamInvite } from './assistantQuery.ts'
import { checkedOperation, hideInvitation, protectInvitation, meetingOperationRequest, type MeetingOperation } from './meetingOperation.ts'

export type Source = { kind: 'task'|'project'|'decision'|'standard'|'method'; id: string; title: string; owner: string }
export type Evidence = { label: string; summary: string; sources: Source[]; reportFilter?: string }
const supported = ['CLAIM','PROGRESS','BLOCK','RESUME','SUBMIT','GUIDANCE','REMIND'] as const
export type TaskProposal = {
  taskId: string; title: string; owner: string; status: string; version: number; currentProgress: number
  draft: { action: typeof supported[number]; progress?: number | null; note: string; nextStep: string }
}

export function checkedProposals(items: TaskProposal[] | undefined, evidence: Evidence[]) {
  if (items == null) return []
  const ids = new Set<string>()
  const sources = evidence.flatMap(e => e.sources).filter(s => s?.kind === 'task')
  if (!Array.isArray(items) || items.length > 8) throw new Error('无法核对任务操作，请重新查询。')
  for (const card of items) {
    const d = card?.draft
    if (!card?.taskId || !d || !supported.includes(d.action) || ids.has(card.taskId)
      || !sources.some(s => s.id === card.taskId && s.title === card.title && s.owner === card.owner)
      || typeof card.title !== 'string' || typeof card.owner !== 'string' || typeof card.status !== 'string'
      || !Number.isSafeInteger(card.version) || card.version < 0
      || !Number.isInteger(card.currentProgress) || card.currentProgress < 0 || card.currentProgress > 100
      || typeof d.note !== 'string' || d.note.length > 1200 || typeof d.nextStep !== 'string' || d.nextStep.length > 400
      || d.progress != null && (d.action !== 'PROGRESS' || !Number.isInteger(d.progress) || d.progress < 0 || d.progress > 100))
      throw new Error('无法核对任务操作，请重新查询。')
    ids.add(card.taskId)
  }
  return items
}

export type ConnectionOption = { id: string; label: string; sources: string[] }
export type ExternalCard = { id: string; label: string; action: string; subject: string; text: string
  progress?: number|null; targets: string[]; resume?: boolean }
export function externalCards(value: unknown): ExternalCard[] {
  const ids = new Set<string>()
  if (!Array.isArray(value) || value.length > 8) throw new Error('无法核对跨系统操作')
  for (const card of value) {
    if (!card || typeof card.id !== 'string' || !/^review-[a-f0-9-]{36}$/.test(card.id) || ids.has(card.id)
      || !['SEND_MAIL','SEND_WELINK','CREATE','CLAIM','PROGRESS','BLOCK','SUBMIT','RESUME'].includes(card.action)
      || ![card.label,card.subject,card.text].every(x => typeof x === 'string')
      || card.resume !== undefined && typeof card.resume !== 'boolean'
      || !Array.isArray(card.targets) || !card.targets.every((x: unknown) => typeof x === 'string')
      || card.progress != null && (card.action !== 'PROGRESS' || !Number.isInteger(card.progress) || card.progress < 0 || card.progress > 100))
      throw new Error('无法核对跨系统操作')
    ids.add(card.id)
  }
  return value
}
export type Reply = { external?: ExternalCard[]; type: 'answer'|'ask'|'partial'|'draft'; text: string; evidence: Evidence[]; proposals?: TaskProposal[]; continuation?: string }
type OperationReply = { type: 'operation'; operation: MeetingOperation }
export type Turn = Reply & { question: string }

// Keep exact private lookups local. Mixed goals go through the scoped agent.
const goal = /分析|建议|排序|排个序|优先|排查|盘点|比较|对比|梳理|整理|汇总|总结|评估|拆解|找出|判断|为什么|怎么办|怎么做|原因|结合|起草|汇报|写一|生成|制定|计划|认领|上报|阻塞原因|解除阻塞|更新|进度改|进展改|改为|标为|标记|改成|提交|跟进|催办|提醒|协调|解决|落后|风险|交给|指派|分配|下发|派发|验收|然后|并且|顺便|同时|再帮我|[，,;；].*(?:并|再|给|请|把|帮|接着)|analy[sz]e|prioriti[sz]e|remind|summari[sz]e|update/i
export function needsConnections(text: string) {
  const q = text.normalize('NFKC').replace(/\s+/g,'')
  // A scoped search, an outcome check or an approval request must not be
  // answered with an unfiltered list of the employee's own items.
  if (/操作回执|提交回执|发送回执|执行回执|(?:消息|通知|邮件|工单|待办|任务|we[-_]?task|we[-_]?link).*(?:发出去|发出了吗|送达|收到没|成功了|提交了吗|建好了吗|执行结果|是否成功|结果如何|有没有发|发了吗|没发出去|执行失败)/i.test(q)) return true
  if (/we[-_]?tasks?/i.test(q) && /(?:工单|任务|待办|issues?|tickets?)/i.test(q)
      && !myWeTaskLookup(q) && !/^(?:请|麻烦)?(?:帮我)?(?:看一下|查看|查一下|查询|看看|列出|显示)?we[-_]?tasks?(?:里|中|上)?的?(?:待办|任务|工单|issues?)(?:有哪些|列表|清单|呢)?[?。!]*$/i.test(q)) return true
  // Leave only ordinary lists on the direct path. A named ticket or subject needs a search.
  if (/(?:we[ -]?task|工单|待办)/i.test(text) &&
      /[A-Za-z][\w.]{0,23}-\d{1,18}\b|[「“《"]|工单号|关键词|主题|相关|包含|关于|搜索|检索|具体内容|详细信息|详情/.test(text)) return true
  return /outlook|邮件|邮箱|we[ -]?link.*(?:通知|发送|发到|转告|消息|纪要)|(?:我有权|跨项目|其他项目|其它项目|未关联|未绑定).*(?:工单|任务)|(?:工单|任务).*(?:结合|对照|查找|提醒|回复|通知|创建|新建)/i.test(text)
}

function knowledgeQuestion(q:string) {
  return /(?:团队|项目|组织|公司)(?:里的|的|内的)?(?:已发布的?)?(?:标准|方法|规范|流程|经验|做法)|项目方法库|团队知识库|查(?:询|一下)?(?:标准流程|已发布方法)|(?:team|project) (?:standards?|playbooks?)/i.test(q)
}
export function workGoal(text: string) {
  const q = hideInvitation(text).normalize('NFKC').trim()
  if (q.startsWith('@') || /^(?:不要|别|不用|无需)(?!.*(?:只查|只看|只帮我|仅查询|只核对))|(?:帮我)?(?:开发|实现|编写|调试).*(?:代码|接口|功能|程序)|(?:项目文件|工作表|数据表|数据集|附件)/.test(q)) return false
  if (needsConnections(q) || knowledgeQuestion(q)) return true
  if (/(?:outlook|邮件|邮箱|we[ -]?link|会议纪要|会议记录|we[ -]?task|工单)/i.test(q)
    && /查|搜|看|读|找|提取|整理|对照|结合|汇总|帮我发|发给|通知|发到|回复|催|创建|新建|分派|转告|写封|发一|发送|跟进|更新|安排|对比|判断|处理|核实|\b(?:send|check|search|find|compare)\b/i.test(q)
    && !/^(?:帮我)?整理会议纪要$/.test(q) && !directQuestion(q)) return true
  return meetingOperationRequest(q) || (
    /we[\s_-]?tasks?|团队(?:的|里|中)?(?:工作|任务|进度|项目|目标|成员|协作|交办)|我的(?:待办|任务)|任务[「“《]|[「“》」”].*任务|任务进度|(?:今天|明天|我的|本周|团队).*(?:会议|日程)|待办|工单|逾期任务|阻塞任务|负责人|待验收|交办给我|工作台/i.test(q)
    && goal.test(q))
}
// The personal workspace has no implicit "last organization" for these reads.
// Team goals, scoped searches, minutes and operations still take the agent path.
export function personalList(text: string) {
  const q = text.normalize('NFKC').toLowerCase().replace(/\s+/g,'').replace(/[?!。]+$/,'')
  if (!q || q.startsWith('@') || q.length > 160) return ''
  if (myWeTaskLookup(text) || /^(?:请|麻烦)?(?:帮我|给我)?(?:查看|查一下|查询|看看|看一下|列出|显示)?(?:我的?|我在)?we[-_]?tasks?(?:里|中|上)?(?:的|有哪些|有什么)?(?:全部|所有|未完成)?的?(?:待办(?:任务)?|任务|工单|issues?)(?:有哪些|列表|清单|呢)?$/.test(q))
    return 'wetask'
  if (/^(?:请|麻烦)?(?:帮我|给我)?(?:查看|查一下|查询|看看|看一下|列出|显示)?(?:我|本人)(?:的|有|还有|所有的?|全部的?)?(?:哪些|什么|多少)?待办(?:任务)?(?:有哪些|列表|清单|呢)?$/.test(q))
    return 'inbox'
  if (/^(?:请)?(?:帮我)?(?:看看|看一下|查一下|查看)?(?:我|本人)?(?:今天|今日)?(?:都)?(?:有|的)?(?:哪些|什么)?(?:会议和待办|待办和会议|welink会议和wetask待办)(?:有哪些)?$/.test(q))
    return 'today'
  if (meetingLookup(text) && !goal.test(q) && !needsConnections(text) &&
      !/组织|团队|项目|已发布|上次|上一场|上一次|上回|内容|讨论|决定|纪要|记录|转写|查找资料|冲突|准备|提醒|如何|建议|分析|资料|参会人|名单|谁参加|谁的|邀请|邮件|(?:工|总|老师|同事|经理|领导)的|别人的|对方的/.test(q))
    return 'meetings'
  return ''
}

// An open work conversation owns free-form replies, including answers to
// clarification questions. Never copy those replies into the project transcript.
export function personalRoute(text: string, active: boolean) {
  const q = text.trim()
  if (!q || q.startsWith('@')) return 'project'
  if (teamInvite(q) || personalList(q)) return 'read'
  const direct = directQuestion(q)
  if (workQuestion(q) && (direct || !workGoal(q) && !active)) return 'read'
  if (active || workGoal(q) && !direct) return 'goal'
  return 'project'
}

// Personal connector results always stay out of model history.
export function directQuestion(text: string) {
  if (knowledgeQuestion(text) || meetingOperationRequest(text) || needsConnections(text) || /会议纪要.*(?:查|搜|提取)|(?:查|搜|提取).*会议纪要/i.test(text)) return false
  const q = text.normalize('NFKC').trim().replace(/\s+/g,'')
  return reportIntent(text) || myWeTaskLookup(text) || /we[-_]?tasks?/i.test(q) && workQuestion(text) && !goal.test(q) || meetingLookup(q) && !goal.test(q) && !/建议|分析|起草|写|结合|比较|冲突|梳理|准备|整理|为什么|如何/.test(q)
    || /^(?:我|团队|我们团队)?(?:有|的|参与的|负责的)?(?:哪些|什么|几个)?项目(?:有哪些)?[?。!呢]*$/.test(q)
    || /^(?:查看|生成|我的)?(?:日报|周报|今日重点|本周进展|工作进展|待办任务|风险任务|逾期任务|目标偏差)[?。!呢]*$/.test(q)
}
export function contextOf(turns: (Turn | OperationReply)[]) {
  return turns.filter(t => t.type !== 'operation').slice(-4)
    .map(t => ({ question: hideInvitation(t.question).slice(0,600), answer: t.evidence?.some(item=>item?.sources?.some(s=>s?.kind==='standard'||s?.kind==='method'))
      ? '此前查阅过项目标准或团队方法。请重新查询可用版本。' : t.text.slice(0,1000) }))
}
export async function askAgent(tenant: string, scope: Record<string,string>, question: string, history: Turn[],
  signal: AbortSignal, progress: (label: string) => void, connections: string[] = [], receipts: string[] = [], permissionRevision?: string): Promise<Reply | OperationReply> {
  const { unitId, projectId, owner, mine } = scope
  const continuation = history.at(-1)?.continuation
  const res = await fetch('/api/teamops/' + encodeURIComponent(tenant) + '/assistant', {
    method: 'POST', credentials: 'same-origin', headers: { 'Content-Type':'application/json', Accept:'application/x-ndjson, application/json' },
    body: JSON.stringify({ question: await protectInvitation(question), history:contextOf(history), continuation, connections, receipts, permissionRevision, projectId, unitId, owner, mine:mine==='true', consent:true }),
    signal: AbortSignal.any([signal,AbortSignal.timeout(1_380_000)]),
  })
  if (res.status === 401) window.dispatchEvent(new Event('finflow:unauthorized'))
  if (res.status === 403) throw new Error('权限或连接已变化，请开始新对话或管理授权。')
  if (!res.ok || !res.body) throw new Error('无法开始对话，请检查当前组织和权限。')
  const reader = res.body.pipeThrough(new TextDecoderStream()).getReader()
  let buffer = ''
  try {
    for (;;) {
      const {done,value} = await reader.read()
      if (done) throw new Error('连接中断，未收到完整回答。')
      buffer += value
      if (buffer.length > 256000) throw new Error('回复过长，请缩小范围。')
      let pos
      while ((pos = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0,pos).trim()
        buffer = buffer.slice(pos+1)
        if (!line) continue
        const event = JSON.parse(line)
        if (event.type === 'progress') { progress(event.text); continue }
        if (event.type === 'error') throw new Error(event.text)
        if (event.type === 'operation') return { type: 'operation', operation: checkedOperation(event.operation) }
        if (!['answer','ask','partial','draft'].includes(event.type) || typeof event.text !== 'string' || !Array.isArray(event.evidence))
          throw new Error('未能读取完整回答。')
        if (event.external != null) event.external = externalCards(event.external)
        if (event.proposals != null) event.proposals = checkedProposals(event.proposals, event.evidence)
        if (event.continuation != null && !/^refs-[0-9a-f-]{36}$/.test(event.continuation)) throw new Error('任务上下文无效，请重新查询。')
        return event
      }
    }
  } finally {
    await reader.cancel().catch(() => {})
  }
}
