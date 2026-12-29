import test from 'node:test'
import assert from 'node:assert/strict'
import { totals, validMinutes, percentage, timeDelta, flowSelection, flowOption, taskHref } from '../src/teamops/impact.ts'

test('manual comparisons preserve losses and have no synthetic savings for missing observations', () => {
  assert.equal(timeDelta({samples:0,manual:0,assisted:0}),'暂无数据')
  assert.equal(timeDelta({samples:3,manual:90,assisted:45}),'平均节省 15 分钟')
  assert.equal(timeDelta({samples:3,manual:40,assisted:61}),'平均多用 7 分钟')
  assert.equal(timeDelta({samples:3,manual:40,assisted:40}),'用时持平')
  assert.equal(timeDelta({samples:30,manual:40,assisted:41}),'平均多用不足 0.1 分钟')
  assert.equal(percentage(0,0),'暂无数据')
  assert.equal(percentage(1,3),'33.3%')
})
test('comparison minutes require integers and a nonzero manual baseline', () => {
  for(const v of ['0','-1','1.1','3x','10081','',' ']) assert.equal(validMinutes(v,1),false,v)
  assert.equal(validMinutes('0',0),true)
  assert.equal(validMinutes('10080',0),true)
})
test('pending submissions do not count as failed or accepted', () => {
  assert.deepEqual(totals([{submitted:5,assisted:4,approved:1,returned:1},{submitted:2,assisted:1,approved:1,returned:0}]),
    {submitted:7,assisted:5,approved:2,returned:1})
})

test('edition attribution requires the current version list, never implicitly selects a template', () => {
  const editions=[{id:'approved',version:1,title:'年度计划'}]
  assert.equal(flowOption({editions}),'')
  assert.equal(flowOption({editions,workflow:'STANDARD',editionId:'old'}),'')
  assert.equal(flowOption({editions,workflow:'STANDARD',editionId:'approved'}),'edition/approved')
  assert.equal(flowSelection('edition/old',editions),undefined)
  assert.equal(flowSelection('constructor',editions),undefined)
  assert.deepEqual(flowSelection('edition/approved',editions),{workflow:'STANDARD',editionId:'approved'})
  assert.deepEqual(flowSelection('PLAN',editions),{workflow:'PLAN'})
})
test('returned work links keep identifiers in their own organization and query field', () => {
  assert.equal(taskHref('east&task=foreign','id/1#'), '#/team?tenant=east%26task%3Dforeign&task=id%2F1%23')
})
