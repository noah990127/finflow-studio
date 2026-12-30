import test from 'node:test'
import assert from 'node:assert/strict'
import { minuteSections, minuteMailParts } from '../src/teamops/minutePresentation.ts'

const minutes = { facts:['当前覆盖 98%'], risks:['会前提案'], decisions:['同意上线'], topics:[], opinions:[], questions:[] }
const sources = { facts:['c'], decisions:['a'], risks:['b'] }
const segments = [{ id:'a', at:'00:12:30' }, { id:'b', at:'' }, { id:'c', at:'00:11:00' }]

test('minutes lead with decisions and link only to addresses in the current transcript', () => {
  const sections = minuteSections(minutes, sources, segments)
  assert.deepEqual(sections.map(x=>x.key),['decisions','risks','facts'])
  assert.deepEqual(sections[0].lines[0].citation,{id:'a',at:'00:12:30',ordinal:1})
  assert.equal(sections[1].lines[0].citation.ordinal,2)
  assert.equal(minuteSections(minutes, sources, segments.slice(1))[0].lines[0].citation,undefined)
  assert.equal(minuteSections(minutes, { decisions: ['a','c'] }, segments)[0].lines[0].citation,undefined)
  assert.equal(minuteSections(minutes, undefined, segments)[0].lines[0].citation,undefined)
  assert.deepEqual(minuteSections(undefined, sources, segments),[])
})

test('mail preview preserves exact approved text and styles only complete, fixed section headings', () => {
  const body='各位同事好，\n\n【会议决策】\n1. 【风险与阻塞】\n【私有标题】\n<img src=x onerror=alert()>\n【共同行动项】\n1. 复核\n   负责人　张明\n'
  const parts=minuteMailParts(body)
  assert.equal(parts.map(x=>x.text).join(''),body)
  assert.deepEqual(parts.filter(x=>x.heading).map(x=>x.text),['【会议决策】','【共同行动项】'])
})
