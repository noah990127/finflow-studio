import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

test('stage connectors join adjacent steps without a trailing line or intercepted clicks', () => {
  const source = readFileSync(new URL('../src/components/ProgressSteps.vue', import.meta.url), 'utf8')
  assert.match(source, /\.progress-step:not\(:last-child\)::before/)
  assert.match(source, /top: 14px;/)
  assert.match(source, /left: 38px;/)
  assert.match(source, /pointer-events: none;/)
  assert.match(source, /button.progress-step-content:focus-visible/)
})
