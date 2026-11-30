import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../src/components/AgentWorkOverview.vue', import.meta.url), 'utf8')
test('creating work opens the single Agent composer before any execution starts', () => {
  const view = readFileSync(new URL('../src/views/ProjectWorkbench.vue', import.meta.url), 'utf8')
  const start = view.slice(view.indexOf('async function startAgentWork'), view.indexOf('const assistant ='))
  assert.match(start, /await assistant.createNewSession\(projectId\)/)
  assert.match(start, /selectedWorkId.value = assistant.sessionId/)
  assert.match(start, /assistant.open = true/)
  assert.match(start, /finflow:focus-agent-input/)
  assert.doesNotMatch(start, /assistant.send\(/)
  assert.doesNotMatch(source, /<textarea|<form/)
})
