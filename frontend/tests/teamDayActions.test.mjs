import test from 'node:test'
import assert from 'node:assert/strict'
import { closingCheck, scopeSummary, taskQuery } from '../src/teamops/explorer.ts'
import { memberQueue, needsDraftLink } from '../src/teamops/todayFocus.ts'
import { meetingOperationRequest } from '../src/teamops/meetingOperation.ts'

const names = {
  unit: id => '部门' + id,
  project: id => '项目' + id,
  person: id => '同事' + id,
}

test('end of day uses the actual role scope, asks for evidence, and never pastes identifiers into a prompt', () => {
  const personal = taskQuery({}, true)
  const team = taskQuery({}, false)
  const owner = taskQuery({projectId:'金融/一组',owner:'未审核的账号'}, false)
  const mine = closingCheck(personal, true)
  const lead = closingCheck(team, true)
  const specific = closingCheck(owner, true)
  assert.match(mine.question, /与我相关.+明早/)
  assert.match(lead.question, /我可见的团队任务.+待人核验/)
  assert.match(specific.question, /当前所选范围内/)
  assert.doesNotMatch(specific.question, /金融|未审核的账号/)
  assert.equal(specific.label,'AI 查漏')
  for (const intent of [mine,lead,specific]) {
    assert.match(intent.question,/引用任务.+已提交与已验收.+待核实.+不修改、不发消息/)
    assert.equal(meetingOperationRequest(intent.question), false)
  }
})

test('missing model or query-only mode offers the real daily report; scoped context handles unassigned buckets', () => {
  const check = closingCheck({owner:'a'},false)
  assert.equal(check.label,'生成日报')
  assert.equal(check.question,'生成日报')
  assert.equal(scopeSummary({mine:'true', unitId:'~', projectId:'~', owner:'~'},names),'与我相关 · 组织直属 · 未关联项目 · 待分派')
  assert.equal(scopeSummary({projectId:'X', owner:'甲', q:'秘密', filter:'STALE'},names),'项目X · 同事甲')
  assert.equal(scopeSummary({},names),'')
})

test('members see a direct runnable queue without inflating one visible task into another counter', () => {
  assert.equal(memberQueue(), undefined)
  assert.equal(memberQueue({MY_NEXT:1,MY_RESPONSE:1}), undefined)
  assert.equal(memberQueue({MY_NEXT:4,MY_RESPONSE:1}).filter,'MY_NEXT')
  assert.equal(memberQueue({MY_NEXT:4,MY_RESPONSE:2}).filter,'MY_RESPONSE')
})

test('a meeting shortcut disappears only when its sole deep link is still shown', () => {
  const drafts = [{meetingId:'aaa'}]
  const cards = [{target:'task',id:'aaa'}, {target:'meeting',id:'aaa'}]
  assert.equal(needsDraftLink([],cards),false)
  assert.equal(needsDraftLink(drafts,cards),false)
  assert.equal(needsDraftLink(drafts,cards.slice(0,1)),true)
  assert.equal(needsDraftLink([...drafts,{meetingId:'bbb'}],cards),true)
})
