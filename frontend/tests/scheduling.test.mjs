import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dailyCron, scheduleLocal, scheduleTime } from '../src/domain/scheduling.ts'

test('daily and weekly schedule use fixed minute-resolution cron',()=>{
  assert.equal(dailyCron('09:30'),'0 30 9 * * *')
  assert.equal(dailyCron('17:05',['MON','FRI']),'0 5 17 * * MON,FRI')
  assert.throws(()=>dailyCron('09:00',[]))
})
test('one-time scheduling uses chosen timezone, not browser timezone',()=>{
  assert.equal(scheduleTime('2026-12-01T09:00','Asia/Shanghai'),'2026-12-01T01:00:00.000Z')
  assert.equal(scheduleLocal('2026-12-01T01:00:00Z','Asia/Shanghai'),'2026-12-01T09:00')
  assert.throws(()=>scheduleTime('2026-03-08T02:30','America/New_York'))
})
test('schedule is available from work execution, not a permanent tab',()=>{
  const view=readFileSync(new URL('../src/components/WorkExecution.vue',import.meta.url),'utf8')
  assert.match(view,/aria-label="设置自动调度"/)
  assert.match(view,/<WorkScheduleDialog v-if="scheduleOpen && !shared"/)
})
