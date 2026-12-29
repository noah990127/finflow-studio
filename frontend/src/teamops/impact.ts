export const workflows:Record<string,string> = {
  REPORT:'写报告', ANALYSIS:'数据分析', MEETING:'会议整理', REVIEW:'审阅核对', PLAN:'规划方案', OTHER:'其他流程',
}
export const edits:Record<string,string> = { NONE:'直接采用', MINOR:'局部修改', MAJOR:'大幅修改', REDONE:'重新制作' }
export const origins:Record<string,string> = {
  MEETING:'会议行动项', METHOD:'项目方法交办', AGENT:'Agent 交办', PLAN:'执行计划', EXTERNAL:'外部来源', DIRECT:'日常交办',
}
export type Edition = { id:string; title:string; version:number }
export type Page<T> = { items:T[]; more:boolean }
export type Flow = { edition:Edition; project:string; uses:number; forks:number; comparison?:Comparison|null }
export type Returned = { id:string; title:string; status:string; returns:number; lastReturn:string }
export type Sample = { version:number; editionId?:string|null; editions?:Edition[]; workflow?:string|null; manual?:number|null; assisted?:number|null; changes?:string|null }
export type Delivery = { source:string; submitted:number; assisted:number; approved:number; returned:number }
export type Comparison = { workflow:string; samples:number; manual:number; assisted:number; modified:number; rewritten:number }
type Reuse = { category:string; name:string; project:string; version:number; uses:number; forks:number }
export type Impact = { asOf:string; flows?:Page<Flow>; since:string; deliveries:Delivery[]; methods:Reuse[]; templates:Reuse[];
  comparisons:Comparison[]; incidents:{label:string; attempts:number; failures:number}[]; admin:boolean }

export function percentage(part:number,total:number) {
  return total>0 ? Number((part*100/total).toFixed(1))+'%' : '暂无数据'
}
export function timeDelta(row:Comparison) {
  if (row.samples<1) return '暂无数据'
  const value=(row.manual-row.assisted)/row.samples
  if (value===0) return '用时持平'
  return (value>0?'平均节省':'平均多用')+(Math.abs(value)<0.1?'不足 0.1':(' '+Number(Math.abs(value).toFixed(1))))+' 分钟'
}
export function validMinutes(value:string,min:number) {
  return /^\d{1,5}$/.test(value) && Number(value)>=min && Number(value)<=10080
}
export function totals(rows:Delivery[]) {
  return rows.reduce((a,b)=>({submitted:a.submitted+b.submitted,assisted:a.assisted+b.assisted,
    approved:a.approved+b.approved,returned:a.returned+b.returned}),{submitted:0,assisted:0,approved:0,returned:0})
}


export function flowOption(sample: Sample) {
  if (sample.workflow!=='STANDARD') return sample.workflow??''
  return sample.editions?.some(e=>e.id===sample.editionId) ? 'edition/'+sample.editionId : ''
}

export function flowSelection(value: string, choices: Edition[] = []) {
  if (Object.hasOwn(workflows,value)) return { workflow:value }
  const choice=choices.find(e=>'edition/'+e.id===value)
  return choice ? { workflow:'STANDARD', editionId:choice.id } : undefined
}

export function taskHref(tenant:string,id:string) {
  return '#/team?' + new URLSearchParams({tenant,task:id})
}
