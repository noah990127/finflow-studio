import type { Directory, TaskDetail } from './types'
import type { MethodContent, MethodDraft } from './playbooks'
import { canDocument } from './playbooks.ts'
import { scenes } from '../domain/dailyWork.ts'

// A title or criterion can select a public recipe but cannot supply any of its
// text. Do not forward notes, filenames, references, people, URLs or permissions.
const intents = [
  [/纪要|会议记录|会议总结|会议行动项/, '会议'],
  [/合同|协议审阅/, '合同'],
  [/周报|周总结|每周进展/, '周报'],
  [/活动方案|活动策划/, '方案'],
  [/故障|缺陷|排障|异常排查|问题定位|修复|回归测试/, '排障'],
  [/开发|联调|接口|上线|发布版本|验收测试|部署/, '研发'],
  [/数据|差异|对账|核算|汇总表|报表|表格|excel/i, '分析'],
] as const

const methods = [
  ...scenes,
  {code:'排障',title:'故障排查',goal:'整理可复现条件、预期与实测差异，列出支持和反驳每个原因的证据，再给出修复与回归验证方案。'},
  {code:'研发',title:'研发交付',goal:'梳理需求边界、受影响模块和兼容性，列出实施顺序、正反例测试、上线前检查与回退条件。'},
] as const

function methodFor(title:string, criteria:string) {
  const match = (s:string) => intents.find(([pattern])=>pattern.test(s))?.[1]
  // The title describes the work. Prefer it to incidental review requirements.
  const code = match(title) ?? match(criteria) ?? '整理'
  return methods.find(item => item.code === code)
}

export function acceptedMethod(detail:TaskDetail, directory:Directory, tenant:string, actor:string) {
  const {task,history} = detail
  if (!tenant || !actor || tenant !== directory.tenant.id || !task.id || task.status !== 'ACCEPTED') return
  // Submission, 100% self-reported progress and AI output are not acceptance.
  const approval = history.find(h => h.version === task.version && h.action === 'ACCEPT'
    && h.fromStatus === 'SUBMITTED' && h.toStatus === 'ACCEPTED')
  if (!approval || !history.some(h => h.version < approval.version && h.action === 'SUBMIT' && h.toStatus === 'SUBMITTED')) return
  const project = canDocument(task, directory, actor)
  if (!project && task.owner !== actor && task.reviewer !== actor && approval.actor !== actor && !task.collaborators?.includes(actor)) return
  const scene = methodFor(task.title,task.criteria)
  if (!scene) return
  const actions = new Set(history.filter(h => h.version < approval.version).map(h => h.action))
  const steps = ['核对本次目标、可用资料和验收要求，列明缺失的输入。']
  const checks = ['每项结论可追溯到本次提供的依据，未证实的内容单列。']
  const cautions = ['只生成草稿，等待本人确认。不要发送、派单或修改外部记录。']
  if (task.dependencyIds?.length || detail.dependencies?.length)
    steps.push('先核对前置交付的版本和验收状态，未满足的依赖标为待解决。')
  if (actions.has('STAGE_VERIFY') || actions.has('STAGE_SUBMIT') || detail.children?.length)
    steps.push('逐阶段列出所需输入、预期结果和核验依据，再汇总可交付部分。')
  steps.push(scene.goal)
  if (actions.has('BLOCK') || actions.has('GUIDANCE'))
    steps.push('逐项记录卡点、影响和解除条件，分别说明已解决和仍需协调的事项。')
  if (actions.has('HANDOVER') || actions.has('APPROVE_TRANSFER'))
    steps.push('交接时列清已定结论、剩余事项和下一步，不猜测责任人。')
  if (actions.has('RETURN') || actions.has('STAGE_RETURN'))
    checks.push('对照验收要求逐条检查，列出不符合项、修订说明和复核结果。')
  if (actions.has('APPROVE_EXTENSION'))
    cautions.push('提前安排复核时间，标明时间冲突和对交付的影响。')
  const method:MethodContent = {
    title:scene.title+'与交付复核',
    scenario:scene.title+'时，按验收要求整理可核对的成果。',
    steps:steps.map((line,index) => (index+1)+'、'+line).join('\n'),
    checks:checks.join('\n'),
    pitfalls:cautions.join('\n'),
  }
  const recipe = {
    title:method.title,
    instructions:['本次目标　【填写：目标】','验收要求　【填写：验收标准】',method.steps,method.checks,method.pitfalls].join('\n'),
  }
  return {project,method,recipe}
}

// Same-tab handoff only. The editor rechecks project permissions with the server,
// never overwrites an existing edition or a multi-step execution retrospective.
let prepared: { actor:string; tenant:string; id:string; version:number; expires:number; content:MethodContent } | undefined
export function prepareMethod(detail:TaskDetail, directory:Directory, tenant:string, actor:string) {
  const result = acceptedMethod(detail,directory,tenant,actor)
  if (!result?.project) return false
  prepared = { actor,tenant,id:detail.task.id,version:detail.task.version,expires:Date.now()+60000,content:result.method }
  return true
}
export function takePreparedMethod(draft:MethodDraft,tenant:string,actor:string) {
  const source = prepared
  if (!source || source.tenant !== tenant || source.actor !== actor || source.id !== draft.taskId) return
  prepared = undefined
  if (source.expires <= Date.now() || source.version !== draft.taskVersion || draft.latest ||
      draft.baseVersion !== 0 || draft.content.steps.trim()) return
  return source.content
}

// This preference is cosmetic. Never store task data or account names in the
// browser. When storage or secure contexts are unavailable retain only tab state.
const dismissed = new Set<string>()
export async function methodKey(tenant:string,actor:string,id:string) {
  const identity = JSON.stringify([tenant,actor,id])
  try {
    const bytes = await crypto.subtle.digest('SHA-256',new TextEncoder().encode(identity))
    return 'teamops:accepted-method:' + Array.from(new Uint8Array(bytes),n=>n.toString(16).padStart(2,'0')).join('')
  } catch { return identity }
}
export function methodDismissed(key:string) {
  if (dismissed.has(key)) return true
  if (!key.startsWith('teamops:accepted-method:')) return false
  try { return localStorage.getItem(key) === '1' } catch { return false }
}
export function dismissMethod(key:string) {
  if (!key) return
  dismissed.add(key)
  if (key.startsWith('teamops:accepted-method:')) {
    try { localStorage.setItem(key,'1') } catch { /* Restricted browser. */ }
  }
}
