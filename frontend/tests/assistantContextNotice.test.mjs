import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const panel = readFileSync(new URL('../src/components/AssistantPanel.vue', import.meta.url), 'utf8')

test('history browsing does not add a persistent work mismatch banner', () => {
  assert.doesNotMatch(panel, /assistant-context-warning|返回当前工作|当前正在查看另一段对话/)
})

test('sending targets the visible conversation regardless of the selected work', () => {
  const send = panel.slice(panel.indexOf('function send()'), panel.indexOf('function switchSession'))
  assert.doesNotMatch(panel, /workSessionId|请先在左侧选择要继续的工作/)
  assert.match(send, /controlsLocked.value \|\| assistant.stopping/)
  assert.match(send, /assistant.send\(props.project.id, text\)/)
  assert.doesNotMatch(send, /assistant.input = ''/)
})

test('welcome shortcuts include business knowledge modeling instead of table checks', () => {
  const suggestions = panel.slice(panel.indexOf('class="prompt-suggestions"'), panel.indexOf('</div>', panel.indexOf('class="prompt-suggestions"')))
  assert.equal((suggestions.match(/<button /g) ?? []).length, 3)
  assert.match(suggestions, />业务知识建模<\/button>/)
  assert.doesNotMatch(suggestions, /检查数据表格/)
  for (const output of ['业务流程图', '业务缺口报告', '业务梳理报告']) assert.ok(suggestions.includes(output))
  assert.match(suggestions, /未明确的业务规则标记为待确认/)
})
