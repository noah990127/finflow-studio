import test from 'node:test'
import assert from 'node:assert/strict'
import { hostedDrafts, explain, meetingAction, todayActions, visibleFocus, todayQueues } from '../src/teamops/todayFocus.ts'

const asOf = '2026-06-08T10:00:00.000Z'
const now = Date.parse(asOf)
const at = minutes => new Date(now + minutes * 60000).toISOString()
const event = { projectId: 'project', title: '项目周会', startsAt: at(30), endsAt: at(90) }
const claim = { id: 'one', title: '准备报告', priority: 'P2', reason: 'MY_NEXT', status: 'PENDING_CLAIM', dueAt: at(150), owner: 'me' }
const review = { id: 'two', title: '核对报价', priority: 'P1', reason: 'MY_REVIEW', status: 'SUBMITTED', dueAt: at(-1), owner: 'abc' }
const decision = { id: 'three', question: '选哪个方案？', status: 'PENDING', dueAt: at(120) }
const empty = { asOf, decisions: [], objectives: { items: [] }, queue: { items: [] } }
const agenda = meetingAction([event], ['project'], now)
const choose = (changes, meeting, draft) => todayActions({ ...empty, ...changes }, meeting, draft,
  id => id === 'me' ? '我负责' : '张同学')

test('top choices combine decisions, direct intervention and an imminent meeting without mutating the queue', () => {
  const items = Object.freeze([review, claim])
  const choices = choose({ decisions: [decision], queue: { items } }, agenda)
  assert.deepEqual(choices.map(x => [x.target, x.id]), [['decision','three'], ['task','two'], ['brief','project']])
  assert.equal(choices[0].label, '待决策')
  assert.equal(choices[1].label, '等我验收')
  assert.match(choices[1].detail, /张同学.*P1.*已逾期/)
  assert.equal(choices[2].title, event.title)
})

test('a staff member sees the actual next step, and guided work precedes waiting for others', () => {
  const waiting = { ...review, reason: 'WAITING_REPLY', status: 'BLOCKED' }
  const choices = choose({ queue: { items: [waiting, claim] } })
  assert.deepEqual(choices.map(x => x.label), ['请认领', '已协调待反馈'])
  assert.match(choices[0].detail, /我负责.*截止/)
  assert.equal(explain({ ...claim, status: 'RETURNED_FOR_REVISION' }), '按反馈修改')
  assert.equal(explain({ ...claim, status: 'IN_PROGRESS' }), '更新进展')
  assert.equal(explain({ ...claim, reason: 'MY_RESPONSE' }), '查看协调意见')
  assert.equal(explain({ ...review, reason: 'STAGE_REVIEW' }), '待我核验阶段')
})

test('a signal and task never take two slots even when more items are available', () => {
  const signal = { id: 's', owner: 'abc', title: '协调报告', reason: '前置阻塞' }
  const risk = { ...review, id: 's', reason: 'DELEGATED_RISK' }
  const choices = choose({ queue: { items: [review, risk, claim] }, signals: [{ ...signal, id: 'two' }, signal] })
  assert.deepEqual(choices.map(x => x.id), ['two', 'one', 's'])
  assert.match(choices[2].detail, /张同学.*前置阻塞/)
})

test('meetings use the snapshot clock, skip ended calls and never open an inaccessible project', () => {
  assert.equal(meetingAction([{ ...event, endsAt: asOf }], ['project'], now), undefined)
  const hidden = meetingAction([event], ['another'], now)
  assert.equal(hidden.action.target, 'agenda')
  assert.equal(hidden.action.id, '')
  const running = { ...event, title: '进行中', startsAt: at(-30) }
  assert.equal(meetingAction([running, event], ['project'], now).action.title, '项目周会')
  assert.equal(meetingAction([running, { ...event, startsAt: at(31) }], ['project'], now).action.title, '进行中')
  const nextWeek = meetingAction([{ ...event, startsAt: at(10080), endsAt: at(10100) }], ['project'], now)
  assert.deepEqual(choose({}, nextWeek), [])
  assert.deepEqual(choose({}), [])
})

test('only authorized reporters see a prompt to fill missing due measurements, never a fabricated gap', () => {
  const missing = { projectName: '预算', projectId: 'q', name: '核验', dueAt: at(-5), reporter: 'me', canReport: true }
  const expected = g => choose({ objectives: { items: [], unreported: [g] } })
  const actions = expected(missing)
  assert.equal(actions[0].label, '目标待补报')
  assert.equal(actions[0].id, missing.projectId)
  assert.match(actions[0].detail, /尚无实测值/)
  assert.deepEqual(expected({ ...missing, canReport: false }), [])
  assert.deepEqual(expected({ ...missing, dueAt: at(5) }), [])
})

test('a goal issue shows the actual gap, and drafts link to the private meeting', () => {
  const risk = { projectName: '预算', projectId: 'q', name: '核验', baseline: 0, target: 10, unit: '项', gap: 2,
    dueAt: at(100), state: 'BEHIND' }
  const draft = { meetingId: 'private', title: '复盘', heldAt: at(-10) }
  const choices = choose({ objectives: { items: [risk] } }, undefined, draft)
  assert.deepEqual(choices.map(x => [x.target, x.id]), [['project', 'q'], ['meeting', 'private']])
  assert.match(choices[0].detail, /还需提高 2 项/)
})

test('members see their own next action first even with a decision, review and imminent meeting', () => {
  for (const reason of ['MY_NEXT', 'MY_RESPONSE']) {
    const queue = { items: [review, { ...claim, reason }] }
    const choices = todayActions({ ...empty, decisions: [decision], queue }, agenda, undefined, id => id, true)
    assert.deepEqual(choices.map(item => item.id), [claim.id, decision.id, review.id])
    assert.equal(choices[0].label, reason === 'MY_NEXT' ? '请认领' : '查看协调意见')
  }
})

test('local device and enterprise drafts share a host list without requiring calendar integration',()=>{
  const a={meetingId:'local',title:'项目周会',status:'DRAFT',heldAt:at(0)}
  const b={...a,meetingId:'server',heldAt:at(-30)}
  assert.deepEqual(hostedDrafts({desktopDrafts:[a],imports:[b,a,{...a,status:'CONFIRMED'}]}),[a,b])
  assert.deepEqual(hostedDrafts({desktopDrafts:[a],imports:[]}),[a])
  assert.deepEqual(hostedDrafts({imports:[b]}),[b])
  assert.deepEqual(hostedDrafts(),[])
})

test('today hides only exact task rows already in the list and keeps decisions and off-page tasks', () => {
  const focus = [{id:'1',target:'task'}, {id:'1',target:'decision'}, {id:'2',target:'task'}]
  assert.deepEqual(visibleFocus(focus,[{id:'1'}]), focus.slice(1))
  assert.deepEqual(visibleFocus(focus,[]), focus)
  assert.deepEqual(visibleFocus(focus,[{id:'1'}],true), [focus[0]])
  assert.deepEqual(visibleFocus([],undefined),[])
})

test('employee shortcuts drill into their own task states, managers see only populated intervention queues', () => {
  const counts = {PENDING_CLAIM:3,IN_PROGRESS:1,NEEDS_HELP:2,MY_REVIEW:1,OVERDUE:1,TODAY:0,REASSIGN:0}
  const kinds = list => list.map(row => row.filter)
  assert.deepEqual(kinds(todayQueues(counts,false)), ['OVERDUE','PENDING_CLAIM','IN_PROGRESS'])
  assert.deepEqual(kinds(todayQueues(counts,true)), ['NEEDS_HELP','MY_REVIEW','OVERDUE'])
  assert.deepEqual(kinds(todayQueues(counts,true,{label:'等我协调 2'})), ['MY_REVIEW','OVERDUE'])
  assert.deepEqual(todayQueues(undefined,false),[])
  assert.deepEqual(todayQueues({},true),[])
})
