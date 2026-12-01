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


test('active canvas follows the running conversation and work progress is a default-open shared disclosure', () => {
  const view = readFileSync(new URL('../src/views/ProjectWorkbench.vue', import.meta.url), 'utf8')
  assert.match(view, /activeAgentWorkContext\(assistant\)/)
  assert.match(view, /:work-id="canvasWorkId"/)
  assert.match(view, /selectedWorkId.value = sessionId/)
  assert.match(source, /class="work-progress-disclosure work-disclosure" :key="work.sessionId" open/)
  assert.doesNotMatch(source, /work-progress-disclosure[^\n]*summary::after/)
  assert.match(source, /awaitingActiveWork/)
})

test('external connections are opened on demand without a permanent business tab', () => {
  const view = readFileSync(new URL('../src/views/ProjectWorkbench.vue', import.meta.url), 'utf8')
  const connections = readFileSync(new URL('../src/components/ConnectionWorkspace.vue', import.meta.url), 'utf8')
  const library = readFileSync(new URL('../src/components/LibraryEntryView.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(view, /title: '业务资料'|businessSection/)
  assert.match(view, /openTab\(\{id:'connections',title:'外部连接',kind:'connections'\}\)/)
  assert.match(view, /v-if="tab.kind !== 'home'"/)
  assert.match(view, /@add-data="addConnection"/)
  assert.match(connections, /BusinessConnectionsPanel :project-id="projectId"/)
  assert.match(connections, /emit\('addData', 'database'\)/)
  assert.match(connections, /emit\('addData', 'api'\)/)
  assert.match(library, /<BusinessWorkspace embedded/)
})
