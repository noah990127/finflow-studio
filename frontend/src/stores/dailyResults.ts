import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { request } from '../api/client'
import type { RunSummary } from '../domain/agentCrewRun'

export type DraftResult = Pick<RunSummary,'id'|'title'|'status'|'createdAt'> &
  { sessionId:string; projectId:string; projectName:string }
type Attention = { actor:string; results:DraftResult[]; active?:DraftResult[]; more:boolean; running:boolean }

// One feed for the signed-in person, including while the team workbench is mounted.
// Keep work data out of browser storage and lock screen notifications.
export const useDailyResults = defineStore('daily-results', () => {
  const actor=ref(''), rows=ref<DraftResult[]>([]), active=ref<DraftResult[]>([]), more=ref(false), running=ref(false)
  const enabled=ref(false), issue=ref(''), preferenceIssue=ref('')
  const supported=window.isSecureContext && 'Notification' in window
  const count=computed(()=>rows.value.length ? rows.value.length+(more.value?'+':'') : '')
  let sequence=0, timer=0, notice: Notification | undefined, known:Set<string> | undefined
  const key=()=> 'studio.daily.notifications.'+encodeURIComponent(actor.value)
  function stop(){
    sequence++
    window.clearTimeout(timer)
    notice?.close()
    notice=known=undefined
    actor.value=issue.value=preferenceIssue.value=''
    rows.value=[]
    active.value=[]
    enabled.value=more.value=running.value=false
  }
  function start(user:string){
    stop()
    if(!user) return
    actor.value=user
    try { enabled.value=supported && Notification.permission==='granted' && localStorage.getItem(key())==='on' } catch { /* session only */ }
    void sync()
  }
  async function toggle(){
    const user=actor.value
    preferenceIssue.value=''
    if(!user || !supported) return
    try {
      if(!enabled.value && await Notification.requestPermission()!=='granted'){
        if(user===actor.value) preferenceIssue.value='请在浏览器中允许此站点发送通知，网页内提醒不受影响。'
        return
      }
      if(user!==actor.value) return
      enabled.value=!enabled.value
      if(!enabled.value) notice?.close()
      localStorage.setItem(key(),enabled.value?'on':'off')
    } catch { if(user===actor.value) preferenceIssue.value='当前浏览器无法保存提醒设置。' }
    void sync()
  }
  async function sync(){
    window.clearTimeout(timer)
    if(!actor.value || (document.hidden && !enabled.value)) return
    const id=++sequence
    try {
      const data=await request<Attention>('/api/assistant/daily/attention',{cache:'no-store'},12000)
      if(id!==sequence) return
      if(data.actor!==actor.value){ stop(); return }
      const arrived=known && data.results.some(r=>!known!.has(r.id))
      rows.value=data.results
      active.value=data.active ?? []
      running.value=data.running
      more.value=data.more
      known=new Set(data.results.map(r=>r.id))
      issue.value=''
      if(arrived && enabled.value && document.hidden && Notification.permission==='granted') {
        try {
          notice=new Notification('工作台有起草结果待查看',{tag:'studio-daily',body:'返回个人工作台核对进度或成果。'})
          notice.onclick=()=>window.focus()
        } catch { preferenceIssue.value='当前设备无法显示系统通知，请在网页内查看。' }
      }
    } catch {
      if(id===sequence) { issue.value='跨项目提醒暂未同步，请刷新重试。'; rows.value=[]; active.value=[]; more.value=running.value=false }
    } finally {
      if(id===sequence && (enabled.value || !document.hidden))
        timer=window.setTimeout(sync, running.value ? 8000 : 60000+Math.random()*10000)
    }
  }
  async function seen(id:string){
    if(!actor.value) return
    const user=actor.value
    try {
      await request('/api/assistant/daily/'+encodeURIComponent(id)+'/seen',{method:'POST',body:'{}'})
      if(user===actor.value) {
        rows.value=rows.value.filter(r=>r.id!==id)
        void sync()
      }
    } catch { if(user===actor.value) issue.value='提醒未能标记已读，成果仍在。' }
  }
  return { actor,rows,active,more,count,running,enabled,supported,issue,preferenceIssue,start,sync,stop,toggle,seen }
})
