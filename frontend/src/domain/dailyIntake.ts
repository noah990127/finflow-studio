import type { WorkSource } from './agentCrewRun'
import type { DraftResult } from '../stores/dailyResults'
import { captureFile, transferInput } from './dailyCapture.ts'
import { classify, scenes, slash, type DailyInput } from './dailyWork.ts'

// Recognize only locally generated snapshots, never a marker in an arbitrary
// pasted message or a user-controlled filename.
export type SnapshotPurpose = 'plan' | 'closing'
const snapshots=new WeakMap<File, SnapshotPurpose>()
export function snapshotPurpose(files:File[] = []) {
  const snapshot=files.find(isSnapshot)
  return snapshot && snapshots.get(snapshot)
}
export function isSnapshot(file:File) { return snapshots.has(file) }
export function refreshedSources(existing:File[], incoming:File[]) {
  const retained=incoming.some(isSnapshot)?existing.filter(file=>!isSnapshot(file)):existing
  return [...retained,...incoming]
}

// Drafts never leave the current tab before the user clicks Start. Keep a goal
// separate from a quoted transcript, a list of assignments, or a screen capture.
export function todayIntake(snapshot:string, purpose:SnapshotPurpose='closing'):DailyInput {
  const notes=purpose==='plan'
    ? '安排今天的工作。只根据待办快照，先列要立即协调、确认或决定的事，再按期限和依赖排出最重要的三项工作。逐项注明排序依据、第一步、交付物和截止时间。缺少依据写待确认，不足三项不要凑数。不代替他人承诺，不分派、不发送、不改任务。'
    : '整理今日收尾。分开列出已完成且有依据的成果、阻塞与待拍板、明天优先做的三件事。逐条写明下一步、负责人和期限，缺失写待确认。不要把收到的待办当作已完成，不足三件不要凑数。'
  if(!snapshot.trim()) throw new Error('没有可核对的待办，未创建草稿。')
  const file=captureFile(snapshot)
  snapshots.set(file,purpose)
  return {scene:5,notes,files:[file]}
}

export function combineNotes(current:string, incoming='') {
  const extra=incoming.trim()
  const body=current.trim()
  if (!extra || ('\n'+body+'\n').includes('\n'+extra+'\n')) return current
  const next=body ? current+'\n'+extra : extra
  if (next.length>11000) throw new Error('两段要求合计超过 11000 字。原稿已保留，请精简或将长记录收为资料后重试。')
  return next
}

// Only reuse the caller's goal from a known version of the daily prompt.
// Never copy the old preference snapshot, model output or source text.
// Unknown prompt versions require an explicit new goal.
export function correctionGoal(input:string) {
  const [header,goal,rules,...lines]=input.split('\n')
  const scene=scenes.findIndex(s=>header===s.title+' · 仅起草，待本人核对' && s.goal===goal)
  if(scene<0 || !rules?.startsWith('每个有依据的结论标出')) return
  while (lines.length && /^(岗位|表达偏好|避免)　".*"$/.test(lines[0])) lines.shift()
  const notes=lines.join('\n')
  if(notes.length>11000) return
  return {scene,notes}
}

// Replaying an old decision using the latest version without telling the author
// would change the meaning of its citations. Require the exact current set.
export function correctionSources(refs:Pick<WorkSource,'id'|'version'>[], available:WorkSource[]) {
  const found=new Map(available.map(r=>[r.id,r]))
  return refs.map(ref=>{
    const row=found.get(ref.id)
    if (!row || row.version!==ref.version) throw new Error('原资料的版本或权限已变化。请重新选择资料后起草。')
    return row
  })
}

export function localPhoto(file:File) {
  return file.size>0 && file.size<=20*1024*1024 && /^image\/(png|jpeg|webp)$/i.test(file.type)
}

export const intakeFormats='.txt,.md,.doc,.docx,.ppt,.pptx,.pdf,.csv,.tsv,.xls,.xlsx,.xlsm,.parquet,.png,.jpg,.jpeg,.webp,.mp3,.wav,.mp4,.m4a,.mkv,.mov,.srt,.vtt'

// Bound local inspection even for pasted transcripts. Detect complete rows, not
// decimal commas, URLs, a person's name alone or a slash command in a quote.
function textKind(text:string) {
  const sample=text.slice(0,12000).trim()
  const lines=sample.split(/\r?\n/).map(s=>s.trim()).filter(Boolean).slice(0,20)
  if(lines.length>1 && ['\t',',','|'].some(c=>{
    const columns=lines[0].split(c).length
    return columns>1 && lines.slice(1,4).every(s=>s.split(c).length===columns) &&
      (c==='\t' || lines.length>=3 || /\d/.test(lines[1]))
  })) return '表格'
  if(/(?:甲方|乙方).{0,80}[:：]|第[一二三四五六七八九十百0-9]+条.{0,24}(?:付款|违约|合同|义务)/u.test(sample)) return '合同条款'
  if(/(?:会议纪要|会议主题|参会人|会议时间|会议记录|会议转写|会议决议|主持人|发言人)[\s：:]|^\d\d:\d\d:\d\d[,\.]\d+ -->/mu.test(sample)) return '会议记录'
  if(/(?:本周工作|本周完成|本周成果|下周计划|周报)[：:\n]/u.test(sample)) return '周报记录'
  if(/(?:活动主题|活动流程|活动预算)[：:]/u.test(sample)) return '活动信息'
  if(lines.some(s=>/^(?:\[?\d\d?:\d\d(?::\d\d)?\]?\s+|[^\s:：]{1,24}\s+\d\d?:\d\d\b|[\p{L}\d_·-]{1,18}[：:]\s*[^/])/u.test(s))) return '消息记录'
  if(lines.length>=3 || sample.length>=350) return '长记录'
  return ''
}

// A normal paste into a goal stays editable. Structured quotes are sources by
// default. The user can take them back for editing in the local draft.
export function intakeTransfer(data:Parameters<typeof transferInput>[0],room?:number) {
  const material=transferInput(data)
  if(!material?.clip || room===undefined || material.clip.length>room) return material
  const text=material.clip.trim()
  if(slash(text) || !textKind(text)) return
  // A colon in a one-line request is weak evidence of a speaker label.
  if(!/[\r\n]/u.test(text) && /^(?:请问|请帮|麻烦|帮我|查询|总结|看看|能否|能不能|如何|怎么|问题|要求|目标|需求|任务|请[：:])/u.test(text)) return
  return material
}

export function suggestScene(goal:string,names:string[]=[],text=''){
  const explicit=slash(goal)
  if(explicit) return {scene:explicit.scene,reason:'已指定场景'}
  const intent=goal.trim().slice(0,200)
  const goalIndex=[/周报|周总结/,/会议纪要|整理会议|会议总结/,/审核?合同|审查协议|合同风险/,/分析数据|数据分析|分析表格/,/活动策划|活动方案/].findIndex(r=>r.test(intent))
  if(goalIndex>=0) return {scene:goalIndex,reason:'按当前目标推荐'}
  const kind=textKind(text)
  const scene=classify(names)
  if(scene!==5) return {scene,reason:'按文件名和类型推荐'}
  if(kind) return {scene:kind==='周报记录'?0:kind==='会议记录'?1:kind==='合同条款'?2:kind==='表格'?3:kind==='活动信息'?4:5,reason:'识别到'+kind}
  if(names.some(name=>/\.(png|webp|jpe?g)$/i.test(name))) return {scene:5,reason:'图片 · 起草时再识别内容'}
  return {scene:5,reason:'按资料类型推荐'}
}

// Reject an old index row after sign-out, account switch, project removal or
// feed refresh. Use the server-provided listing's title and scope, not the click.
export function indexedResult(actor:string,feedActor:string,rows:DraftResult[],item:DraftResult){
  if(!actor || actor!==feedActor || !item?.id || !item.sessionId || !item.projectId) return
  return rows.find(row=>row.id===item.id && row.projectId===item.projectId && row.sessionId===item.sessionId
    && ['FAILED','SUCCEEDED','WAITING','RUNNING'].includes(row.status))
}
