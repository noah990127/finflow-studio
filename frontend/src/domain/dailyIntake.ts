import type { WorkSource } from './agentCrewRun'
import { captureFile } from './dailyCapture.ts'
import { scenes, type DailyInput } from './dailyWork.ts'

// Recognize only locally generated snapshots, never a marker in an arbitrary
// pasted message or a user-controlled filename.
const snapshots=new WeakSet<File>()
export function isSnapshot(file:File) { return snapshots.has(file) }
export function refreshedSources(existing:File[], incoming:File[]) {
  const retained=incoming.some(isSnapshot)?existing.filter(file=>!isSnapshot(file)):existing
  return [...retained,...incoming]
}

// Drafts never leave the current tab before the user clicks Start. Keep a goal
// separate from a quoted transcript, a list of assignments, or a screen capture.
export function todayIntake(snapshot:string):DailyInput {
  const notes='整理今日收尾。分开列出已完成且有依据的成果、阻塞与待拍板、明天优先做的三件事。逐条写明下一步、负责人和期限，缺失写待确认。不要把收到的待办当作已完成，不足三件不要凑数。'
  if(!snapshot.trim()) throw new Error('没有可核对的待办，未创建收尾草稿。')
  const file=captureFile(snapshot)
  snapshots.add(file)
  return {scene:5,notes,files:[file]}
}

export function combineNotes(current:string, incoming='') {
  const extra=incoming.trim()
  const body=current.trim()
  if (!extra || body===extra || body.endsWith('\n'+extra)) return current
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
