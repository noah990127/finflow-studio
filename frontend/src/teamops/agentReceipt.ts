import { actionLabels } from './formSupport.ts'

// Prefill only an explicit, unambiguous destination in the employee's own text.
// Mentioning an address in quoted material or a negative constraint is not enough.
export function mailTarget(question: string) {
  const addresses = question.match(/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/g) ?? []
  if (addresses.length!==1 || /不要|别发|不发|不能|禁止|排除|勿发|do not|don't|never|except/i.test(question)) return ''
  const prefix = question.slice(0,question.indexOf(addresses[0]))
  return /(?:发送至|发至|发给|邮件给|发送给|发到|收件人|收件邮箱|收件地址|\bto)\s*[:：]?\s*$/i.test(prefix) ? addresses[0] : ''
}

export function operationName(action: string) {
  if (action === 'SEND_MAIL') return '发送邮件'
  if (action === 'SEND_WELINK') return '发送 WeLink 消息'
  if (action === 'CREATE') return '新建 WeTask 工单'
  return 'WeTask · ' + (actionLabels[action] ?? '任务操作')
}

export const receiptStates: Record<string,string> = {
  SKIP:'已跳过，没有提交。', QUEUED:'已提交，等待连接器处理。', LEASED:'正在处理，等待回执。', RUNNING:'正在处理，等待回执。',
  SENT:'已收到成功回执。', SUCCEEDED:'已收到成功回执。', CONFLICT:'记录已变更，请重新查询。',
  VERIFYING:'正在向 WeTask 核实结果，请勿重复提交。', CANCELLED:'已取消，没有执行。',
  REVOKED:'授权已变化，请重新核对连接。', EXPIRED:'请求已过期，请核对来源。', FAILED:'执行失败，请核对来源。',
  UNCERTAIN:'结果待核实，请先检查原系统，避免重复操作。', UNKNOWN:'未能核对结果，请先检查原系统。'
}

export function receiptPhase(state:string) {
  if (['SENT','SUCCEEDED','CANCELLED','SKIP'].includes(state)) return 'finished'
  if (['QUEUED','LEASED','RUNNING','VERIFYING'].includes(state)) return 'pending'
  return 'attention'
}
