export async function businessRequest<T>(project:string,path:string,method='GET',body?:unknown):Promise<T>{
 const response=await fetch(`/api/projects/${encodeURIComponent(project)}/business${path}`,{method,credentials:'same-origin',headers:body?{'Content-Type':'application/json'}:{},body:body?JSON.stringify(body):undefined})
 if(response.status===404)throw new Error('当前后端尚未加载这项业务能力，请更新服务后重试')
 if(response.status===401)window.dispatchEvent(new Event('finflow:unauthorized'))
 if(!response.ok){const error=await response.json().catch(()=>({}));throw new Error(error.message||'业务资料暂时无法读取')}
 const text=await response.text();return (text?JSON.parse(text):undefined) as T
}
export type BusinessField={key:string;label:string;type:'text'|'number'|'boolean'|'date';required:boolean}
export type BusinessObject={id:string;key:string;title:string;version:number;schema:{fields:BusinessField[];views:Array<{id:string;title:string;type:string}>};rows:Array<Record<string,unknown>>;evidence:string[];actor:string;runId:string;updatedAt:string}
export type SourceRevision={id:string;itemKey:string;revision:string;title:string;content:string;sourceUrl:string;happenedAt:string;receivedAt:string}
export type SourceCollection={key:string;title:string;count:number}
export type Automation={id:string;sessionId:string;definitionId:string;title:string;intervalMinutes:number;enabled:boolean;nextAt:string;lastRun:string;error:string}

export type ScheduleType = 'INTERVAL' | 'CRON' | 'ONCE'
export type WorkSchedule = Automation & {scheduleType:ScheduleType;cronExpression:string;timezone:string;firstAt:string|null}
export type ScheduleFire = {id:string;scheduledAt:string;status:string;firstRunId:string;runId:string;retryCount:number;error:string;updatedAt:string}
export type ScheduleState = {binding?:WorkSchedule;history:ScheduleFire[]}
export type ScheduleSave = {sessionId:string;definitionId:string;title:string;intervalMinutes:number;enabled:boolean;scheduleType:ScheduleType;cronExpression:string;timezone:string;firstAt?:string}
export const workSchedule = {
  state: (project:string,session:string) => businessRequest<ScheduleState>(project,`/automations/work/${encodeURIComponent(session)}`),
  save: (project:string,body:ScheduleSave) => businessRequest<WorkSchedule>(project,'/automations','POST',body),
  pause: (project:string,id:string) => businessRequest<void>(project,`/automations/${encodeURIComponent(id)}/pause`,'POST'),
}
