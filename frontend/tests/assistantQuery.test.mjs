import test from 'node:test'
import assert from 'node:assert/strict'
import { teamInvite, workQuestion, followup, workFollowup, meetingLookup, agendaItems } from '../src/teamops/assistantQuery.ts'

test('the personal assistant routes only workspace reads, never ordinary project instructions', () => {
  for (const text of ['看一下我现在有哪些会议','我今天有几个会？','明天下午有会吗？','我的会议','我的周报','今天先做什么','我有哪些待办','下周二的日程','my meetings today'])
    assert.ok(workQuestion(text),text)
  for (const text of ['我现在有机会吗','帮我取消所有会议','整理会议纪要','给大家发送会议通知','@小林 看看会议','生成一份周会总结','别查询我的日程','帮我分析会议数据','把工作表的日报发给我','我的会议任务有哪些'])
    assert.equal(workQuestion(text),false,text)
  assert.equal(meetingLookup('帮我安排一场会议'),false)
  assert.equal(meetingLookup('上次研发例会讨论了什么？'),true)
  assert.equal(meetingLookup('本周和数据组件有关的会议有哪些？'),true)
  assert.equal(followup('本周和数据组件有关的有哪些？',true),'本周和数据组件有关的会议有哪些')
  assert.equal(followup('本周和数据组件有关的有哪些？',false),'本周和数据组件有关的有哪些？')
})

test('employee numbers only prefill a roster for explicit requests and retain leading zeroes',()=>{
  assert.equal(teamInvite('把工号00123、abc-7加到这个团队'),'00123\nabc-7')
  assert.equal(teamInvite('请帮我将员工工号为 0003 加入团队'),'0003')
  for (const q of ['帮我移除工号123','不要添加工号654','员工工号是123吗','帮我找张三的工号','转发工号清单']) assert.equal(teamInvite(q),'')
})

test('a short date follows the last meeting question only', () => {
  assert.equal(followup('那明天下午呢？',true),'明天下午有哪些会议')
  assert.equal(followup('明天呢',false),'明天呢')
  assert.equal(followup('现在有什么任务',true),'现在有什么任务')
})

test('both workspaces keep linked tasks and project follow-ups on the private scoped read path', () => {
  for (const text of ['我有哪些 WeTask 任务', '查一下 WeTask 工单', 'WeTask 待办']) assert.ok(workQuestion(text))
  for (const text of ['帮我修改 WeTask 任务','给我提交 WeTask 工单','取消我在 WeTask 的任务']) assert.equal(workQuestion(text),false)
  assert.equal(workFollowup('那未绑定的呢',false,true),'哪些项目未绑定 WeTask')
  assert.equal(workFollowup('已关联的呢',false,false),'已关联的呢')
})

test('calendar and desktop are ordered by instant, respecting the exclusive end and separate same-provider rows',()=>{
  const calendar={title:'评审',start:'2026-12-01T01:00:00Z',source:'Outlook'}
  const result={items:[calendar],start:'2026-12-01T00:00:00Z',end:'2026-12-02T00:00:00Z'}
  const local=[{...calendar,source:'WeLink',start:'2026-12-01T09:00:00+08:00'},
    {...calendar,source:'WeLink',start:result.end},{...calendar,source:'WeLink',start:result.start,title:'早会'}]
  const rows=agendaItems(result,local)
  assert.deepEqual(rows.map(r=>r.source),['WeLink','Outlook / WeLink'])
  assert.equal(agendaItems({...result,next:true},local)[0].title,'早会')
  assert.deepEqual(agendaItems({...result,next:true,topic:'评审'},local).map(r=>r.source),['Outlook / WeLink'])
  assert.equal(agendaItems(result,[...local,local[0]]).length,3)
  assert.equal(calendar.source,'Outlook')
})

test('personal project questions use the private team answer, not project chat', () => {
  for (const text of ['我有哪些wetask项目', '查看我的 We Task 项目', '我参与了哪些ＷｅＴａｓｋ项目？', 'list my WeTask projects', '我负责的项目', '我参与了哪些项目', '我的项目有哪些'])
    assert.equal(workQuestion(text), true, text)
  for (const text of ['帮我实现 WeTask 项目查询', '@助手 我有哪些wetask项目', '删除我的 WeTask 项目', '不要查询 WeTask 项目', '帮我总结 WeTask 项目'])
    assert.equal(workQuestion(text), false, text)
})
