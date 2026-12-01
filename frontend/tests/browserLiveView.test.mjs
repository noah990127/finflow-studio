import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
const read = path => readFileSync(new URL(path,import.meta.url),'utf8')
test('remote browser is an on-demand canvas tab with independent view and task lifecycle',()=>{
  const workspace=read('../src/views/ProjectWorkbench.vue')
  assert.match(workspace,/function openBrowserView\(taskId: string\)/)
  assert.match(workspace,/function browserViewEnded\(taskId: string\)/)
  assert.match(workspace,/<BrowserLiveView v-else-if="activeTab\?\.kind === 'browser'/)
  assert.doesNotMatch(workspace,/const tabs = ref<Tab\[]>\(\[.*kind: 'browser'/)
})
test('remote browser uses official noVNC and never exposes the worker address or credentials',()=>{
  const view=read('../src/components/BrowserLiveView.vue')
  assert.match(view,/await import\('@novnc\/novnc'\)/)
  assert.match(view,/browserViewerTicket\(props\.taskId, mode\.value\)/)
  assert.match(view,/rfb\.viewOnly = mode\.value !== 'control'/)
  assert.match(view,/new URL\(ticket\.path, window\.location\.origin\)/)
  assert.match(view,/onBeforeUnmount\(\(\) => \{ disposed = true; clearInterval\(timer\); disconnect\(\) \}\)/)
  assert.doesNotMatch(view,/590[12]|BROWSER_AGENT_TOKEN|localhost:800[34]/)
})
test('fixed browser procedures can open the same viewer from execution progress',()=>{
  const progress=read('../src/components/BrowserExecutionProgress.vue')
  assert.match(progress,/v-if="record.remoteViewer\?\.available"/)
  assert.match(progress,/emit\('openViewer',record.taskId\)/)
})
