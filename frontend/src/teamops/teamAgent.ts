import { meetingLookup } from './assistantQuery.ts'
import { checkedOperation, hideInvitation, protectInvitation, meetingOperationRequest, type MeetingOperation } from './meetingOperation.ts'

export type Source = { kind: 'task'|'project'|'decision'; id: string; title: string; owner: string }
export type Evidence = { label: string; summary: string; sources: Source[] }
export type Reply = { type: 'answer'|'ask'|'partial'|'draft'; text: string; evidence: Evidence[] }
type OperationReply = { type: 'operation'; operation: MeetingOperation }
export type Turn = Reply & { question: string }

// Personal connector results always stay out of model history.
export function directQuestion(text: string) {
  if (meetingOperationRequest(text)) return false
  const q = text.normalize('NFKC').trim().replace(/\s+/g,'')
  return /we[-_]?tasks?/i.test(q) || meetingLookup(q) && !/建议|分析|起草|写|结合|比较|冲突|梳理|准备|整理|为什么|如何/.test(q)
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
  const res = await fetch('/api/teamops/' + encodeURIComponent(tenant) + '/assistant', {
    method: 'POST', credentials: 'same-origin', headers: { 'Content-Type':'application/json', Accept:'application/x-ndjson, application/json' },
    body: JSON.stringify({ question: await protectInvitation(question), history:contextOf(history), projectId, unitId, owner, mine:mine==='true', consent:true }),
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
        return event
      }
    }
  } finally {
    await reader.cancel().catch(() => {})
  }
}
