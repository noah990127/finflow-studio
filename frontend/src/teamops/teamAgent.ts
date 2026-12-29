import { meetingLookup, myWeTaskLookup, workQuestion, teamInvite } from './assistantQuery.ts'
import { checkedOperation, hideInvitation, protectInvitation, meetingOperationRequest, type MeetingOperation } from './meetingOperation.ts'

export type Source = { kind: 'task'|'project'|'decision'; id: string; title: string; owner: string }
export type Evidence = { label: string; summary: string; sources: Source[] }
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

export type Reply = { type: 'answer'|'ask'|'partial'|'draft'; text: string; evidence: Evidence[]; proposals?: TaskProposal[]; continuation?: string }
type OperationReply = { type: 'operation'; operation: MeetingOperation }
export type Turn = Reply & { question: string }

// Keep exact private lookups local. Mixed goals go through the scoped agent.
const goal = /分析|建议|排序|排个序|优先|排查|盘点|比较|对比|梳理|整理|汇总|总结|评估|拆解|找出|判断|为什么|怎么办|怎么做|原因|结合|起草|汇报|写一|生成|制定|计划|认领|上报|阻塞原因|解除阻塞|更新|进度改|进展改|改为|标为|标记|改成|提交|跟进|催办|提醒|协调|解决|落后|风险|交给|指派|分配|下发|派发|验收|然后|并且|顺便|同时|再帮我|[，,;；].*(?:并|再|给|请|把|帮|接着)|analy[sz]e|prioriti[sz]e|remind|summari[sz]e|update/i
export function workGoal(text: string) {
  const q = hideInvitation(text).normalize('NFKC').trim()
  if (q.startsWith('@') || /^(?:不要|别|不用|无需)|(?:帮我)?(?:开发|实现|编写|调试).*(?:代码|接口|功能|程序)|(?:项目文件|工作表|数据表|数据集|附件)/.test(q)) return false
  return meetingOperationRequest(q) || (
    /we[\s_-]?tasks?|团队(?:的|里|中)?(?:工作|任务|进度|项目|目标|成员|协作|交办)|我的(?:待办|任务)|任务[「“《]|[「“》」”].*任务|任务进度|(?:今天|明天|我的|本周|团队).*(?:会议|日程)|待办|工单|逾期任务|阻塞任务|负责人|待验收|交办给我|工作台/i.test(q)
    && goal.test(q))
}
// An open work conversation owns free-form replies, including answers to
// clarification questions. Never copy those replies into the project transcript.
export function personalRoute(text: string, active: boolean) {
  const q = text.trim()
  if (!q || q.startsWith('@')) return 'project'
  if (teamInvite(q)) return 'read'
  const direct = directQuestion(q)
  if (workQuestion(q) && (direct || !workGoal(q) && !active)) return 'read'
  if (active || workGoal(q) && !direct) return 'goal'
  return 'project'
}

// Personal connector results always stay out of model history.
export function directQuestion(text: string) {
  if (meetingOperationRequest(text)) return false
  const q = text.normalize('NFKC').trim().replace(/\s+/g,'')
  return myWeTaskLookup(text) || /we[-_]?tasks?/i.test(q) && workQuestion(text) && !goal.test(q) || meetingLookup(q) && !goal.test(q) && !/建议|分析|起草|写|结合|比较|冲突|梳理|准备|整理|为什么|如何/.test(q)
    || /^(?:我|团队|我们团队)?(?:有|的|参与的|负责的)?(?:哪些|什么|几个)?项目(?:有哪些)?[?。!呢]*$/.test(q)
    || /^(?:查看|生成|我的)?(?:日报|周报|今日重点|本周进展|工作进展|待办任务|风险任务|逾期任务|目标偏差)[?。!呢]*$/.test(q)
}
export function contextOf(turns: (Turn | OperationReply)[]) {
  return turns.filter(t => t.type !== 'operation').slice(-4)
    .map(t => ({ question: hideInvitation(t.question).slice(0,600), answer: t.text.slice(0,1000) }))
}
export async function askAgent(tenant: string, scope: Record<string,string>, question: string, history: Turn[],
  signal: AbortSignal, progress: (label: string) => void): Promise<Reply | OperationReply> {
  const { unitId, projectId, owner, mine } = scope
  const continuation = history.at(-1)?.continuation
  const res = await fetch('/api/teamops/' + encodeURIComponent(tenant) + '/assistant', {
    method: 'POST', credentials: 'same-origin', headers: { 'Content-Type':'application/json', Accept:'application/x-ndjson, application/json' },
    body: JSON.stringify({ question: await protectInvitation(question), history:contextOf(history), continuation, projectId, unitId, owner, mine:mine==='true', consent:true }),
    signal: AbortSignal.any([signal,AbortSignal.timeout(1_380_000)]),
  })
  if (res.status === 401) window.dispatchEvent(new Event('finflow:unauthorized'))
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
        if (event.proposals != null) event.proposals = checkedProposals(event.proposals, event.evidence)
        if (event.continuation != null && !/^refs-[0-9a-f-]{36}$/.test(event.continuation)) throw new Error('任务上下文无效，请重新查询。')
        return event
      }
    }
  } finally {
    await reader.cancel().catch(() => {})
  }
}
