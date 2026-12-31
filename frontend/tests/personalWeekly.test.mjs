import test from 'node:test'
import assert from 'node:assert/strict'
import { personalWeekRequest, weeklyTeam, weeklyLabel, verifiedWeekly } from '../src/teamops/personalWeekly.ts'

const a = { id:'team-one', name:'数据平台', role:'LEADER' }
const b = { id:'team-two', name:'数据平台', role:'MEMBER' }

test('weekly selection distinguishes duplicate names and never switches silently after revocation', () => {
  assert.equal(weeklyTeam([]), undefined)
  assert.equal(weeklyTeam([a]), a)
  assert.equal(weeklyTeam([a,b]), undefined)
  assert.notEqual(weeklyLabel(a,[a,b]), weeklyLabel(b,[a,b]))
  assert.equal(weeklyTeam([a,b], b.id), b)
  assert.equal(weeklyTeam([a], b.id), undefined)
  assert.equal(weeklyTeam([a], ''), undefined)
})
test('weekly reports use only the personal projection even for a leader', () => {
  assert.deepEqual(personalWeekRequest, { q:'生成周报', mine:true })
  const weekly = { filter:'WEEK', report:{scope:'数据平台 · 与我相关的任务'} }
  assert.equal(verifiedWeekly(weekly, a), weekly)
  for (const change of [{filter:'DAILY'}, {report:undefined}, {owner:'someone'}, {unitId:'u'}, {projectId:'p'},
    {report:{scope:'数据平台 · 我可见的团队任务'}}, {report:{scope:'研发 · 与我相关的任务'}}]) {
    assert.throws(() => verifiedWeekly({...weekly,...change}, a), /本人周报/)
  }
})
