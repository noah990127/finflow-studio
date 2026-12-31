import { dayRows, rankDay, type DayRow } from './dayFocus.ts'
import { inboxKey, type InboxPage } from './personal.ts'
import type { WeTaskInboxPage } from './weTaskInbox'
import type { DraftResult } from '../stores/dailyResults'
import type { OfficeRoom } from '../domain/officeCollaboration'

const reasons={
  NEEDS_HELP:[0,'同事遇到阻塞','帮忙协调'],
  MY_APPROVAL:[0,'变更待你批准','核对变更'],
  REASSIGN:[1,'分工需要调整','核对分工'],
  WAITING_REPLY:[6,'已协调，等回复','查看进展'],
  DELEGATED_RISK:[2,'交办事项有风险','核对风险'],
  OVERDUE:[2,'未按期完成','跟进进展'],
} as const
type MorningItem = {tenantId:string;tenantName:string;id:string;title:string;version:number;at:string|null;owner:string}
  & ({kind:'MINUTES';reason:'DRAFT'}|{kind:'SUPPORT';reason:keyof typeof reasons})
export type Morning = {actor:string;asOf:string;items:MorningItem[];more:boolean}
type Sources = {
  actor:string; now:number; withWaiting?:boolean; page?:InboxPage; remote?:WeTaskInboxPage; panel?:Morning
  drafts?:{actor:string;rows:DraftResult[];active:DraftResult[]}; rooms?:OfficeRoom[]
}
export const groups={review:'待我确认',work:'优先推进',active:'AI 处理中'}
export type Group=keyof typeof groups
export const groupOf=(row:DayRow):Group=>row.group ?? 'review'
export const panelKey=(item:MorningItem)=>(item.kind==='MINUTES'?'meeting:':'team:')+inboxKey(item)
export const draftKey=(item:DraftResult)=>'draft:'+JSON.stringify([item.projectId,item.sessionId,item.id])

// Use the task's authoritative key even when it arrives in both the manager and participant views.
// Never infer identity from titles, owner names or a bare upstream ticket number.
export function morningRows({actor,now,page,remote,panel,drafts,rooms,withWaiting}:Sources):DayRow[] {
  if (!actor) return []
  const rows=new Map(dayRows(page,remote,now,withWaiting).map(row=>[row.key,row]))
  if (page?.hasTeams && panel?.actor===actor) for(const item of panel.items){
    const key=panelKey(item)
    const current=rows.get(key)
    if (current && (current.version??0)>item.version) continue
    const base={key,title:item.title,source:item.tenantName,version:item.version}
    if (item.kind==='MINUTES') {
      rows.set(key,{...base,rank:1.5,overdue:false,why:'纪要草稿待确认',action:'核对纪要',group:'review'})
    } else if (Object.hasOwn(reasons,item.reason)) {
      const [rank,why,action]=reasons[item.reason]
      if(current && current.rank<=rank && current.version===item.version) continue
      const review=item.reason==='MY_APPROVAL' || item.reason==='REASSIGN'
      rows.set(key,{...base,rank,why,action,group:review?'review':'work',
        source:[base.source,item.owner].filter(Boolean).join(' · '),due:item.at,
        overdue:!!item.at && Date.parse(item.at)<now})
    }
  }
  if (drafts?.actor===actor) for(const item of [...drafts.rows,...drafts.active]){
    const key=draftKey(item)
    if(rows.has(key) || item.status==='CANCELED') continue
    const active=item.status==='RUNNING', failed=item.status==='FAILED'
    rows.set(key,{key,title:item.title,source:'私人草稿 · '+item.projectName,rank:active?8:failed?2:3.75,
      why:active?'AI 正在起草':failed?'起草中断':'初稿待核对',group:active?'active':'review',
      overdue:false,action:active?'查看进度':failed?'查看原因':'打开初稿'})
  }
  for(const room of rooms ?? []){
    if (Date.parse(room.expiresAt)<=now) continue
    const key='office:'+room.id, active=room.state==='ACTIVE'
    rows.set(key,{key,title:room.title,version:room.version,source:room.projectName,rank:active?3:1,
      why:active?room.ownerName+' 邀请你协同':'协同保存待核对',action:active?'进入协同':'核对保存',group:active?'work':'review',overdue:false})
  }
  if (page?.canvasReviews) rows.set('canvas',{key:'canvas',title:'有 '+page.canvasReviews+' 份成果等你评审',
    source:'团队协作',why:'待核对',rank:1,action:'查看评审',overdue:false,group:'review'})
  return rankDay([...rows.values()],now)
}
