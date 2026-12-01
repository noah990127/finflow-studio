export function scheduleTime(value:string, zone:string) {
  const match = /^(\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d)$/.exec(value)
  if (!match) throw new Error('请选择有效的执行日期和时间')
  const parts=match.slice(1).map(Number), target=Date.UTC(parts[0]!,parts[1]!-1,parts[2]!,parts[3]!,parts[4]!)
  const formatter=new Intl.DateTimeFormat('en-CA',{timeZone:zone,year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hourCycle:'h23'})
  const wall=(instant:number)=>{const p=Object.fromEntries(formatter.formatToParts(new Date(instant)).map(i=>[i.type,i.value]));return Date.UTC(Number(p.year),Number(p.month)-1,Number(p.day),Number(p.hour),Number(p.minute))}
  let instant=target
  for(let i=0;i<4;i++){const d=target-wall(instant);if(!d)break;instant+=d}
  if(wall(instant)!==target)throw new Error('所选时区中该时间不存在，请调整执行时间')
  return new Date(instant).toISOString()
}
export function scheduleLocal(instant:string,zone:string) {
  const format=new Intl.DateTimeFormat('en-CA',{timeZone:zone,year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hourCycle:'h23'})
  const p=Object.fromEntries(format.formatToParts(new Date(instant)).map(i=>[i.type,i.value]));return `${p.year}-${p.month}-${p.day}T${p.hour}:${p.minute}`
}
export function dailyCron(time:string,days?:string[]) {
  const [hour,minute]=time.split(':').map(Number)
  if(!Number.isInteger(hour)||!Number.isInteger(minute)||hour!<0||hour!>23||minute!<0||minute!>59)throw new Error('请选择有效的执行时间')
  if(days&&!days.length)throw new Error('请至少选择一个执行日')
  return `0 ${minute} ${hour} * * ${days?.join(',')||'*'}`
}
export const scheduleStatusLabels:Record<string,string>={DISPATCHING:'准备执行',DISPATCH_FAILED:'派发待核对',QUEUED:'等待执行',RUNNING:'正在执行',WAITING_INPUT:'等待输入',RETRYING:'自动恢复中',SUCCEEDED:'执行完成',FAILED:'执行失败',CANCELED:'已停止',CANCEL_REQUESTED:'正在停止',SKIPPED:'已跳过'}
