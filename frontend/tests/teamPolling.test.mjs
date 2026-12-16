import test from 'node:test'
import assert from 'node:assert/strict'
import { pollDelay } from '../src/teamops/polling.ts'

test('open work stays fresh while background badges, unfocused tabs and failures spread load', () => {
  assert.equal(pollDelay(0, true, true, 0.5), 3000)
  assert.ok(pollDelay(0, true, true, 0) < pollDelay(0, true, true, 1))
  assert.ok(pollDelay(0, true, false, 0) > pollDelay(0, true, true, 1))
  assert.ok(pollDelay(0, false, false, 0) > pollDelay(0, false, true, 1))
  assert.ok(pollDelay(100, false, false, 1) <= 30000)
  assert.ok(pollDelay(1, true, true, 0) > pollDelay(0, true, true, 1))
})
