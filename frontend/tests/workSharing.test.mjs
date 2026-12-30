import { readFileSync, existsSync } from 'node:fs'
import { test } from 'node:test'
import assert from 'node:assert/strict'
const read = path => readFileSync(new URL('../src/' + path, import.meta.url), 'utf8')

test('shared Agent header has no orphan toolbar and fills the available width', () => {
  const panel = read('components/AssistantPanel.vue')
  assert.match(panel, /'assistant-header-shared': shared/)
  assert.match(panel, /<div v-if="!shared" class="assistant-control-row">/)
  const css = read('styles/assistant.css')
  assert.match(css, /\.assistant-codex-panel \.assistant-header\s*\{[^}]*grid-template-columns: minmax\(0, 1fr\);[^}]*justify-content: stretch;/)
  assert.match(css, /\.assistant-codex-panel \.assistant-header-shared\s*\{[^}]*min-height: 68px;/)
  assert.match(css, /\.assistant-context-label\s*\{[^}]*min-width: 0;[^}]*text-overflow: ellipsis;/)
})

test('sharing stays in the native work and conversation surfaces', () => {
  const view = read('views/ProjectWorkbench.vue')
  assert.match(view, /<AgentWorkOverview[^>]+:shared="sharedState"/)
  assert.match(view, /<AssistantPanel[^>]+:share-state=/)
  assert.doesNotMatch(view, /SharedWorkContent|sharedApi/)
  assert.equal(existsSync(new URL('../src/components/SharedWorkContent.vue', import.meta.url)), false)
  assert.match(read('components/AgentWorkOverview.vue'), /props.shared\?\.fixed/)
})
test('shared conversation keeps retry IDs and lets viewers ask without direct execution', () => {
  const panel = read('components/AssistantPanel.vue')
  assert.match(panel, /submittedText !== text/)
  assert.match(panel, /workSharing.converse\(state.id, text, sharedRequest\)/)
  assert.doesNotMatch(panel, /workSharing.submit\(/)
  assert.doesNotMatch(panel, /:readonly="shareState\?\.permission === 'VIEW'"/)
  assert.match(panel, /r.actor === props.shareState\?\.viewer/)
  assert.match(panel, /:update-key="\[shareState\?\.fixed.runs, sharedTurns, sharedBusy\]"/)
  assert.doesNotMatch(panel, /Teleport|shared-assistant-content/)
})
test('shared document reads use scoped endpoints and never restore editable drafts', () => {
  const doc = read('components/NativeDocument.vue')
  assert.match(doc, /props.shareId \? await workSharing.document/)
  assert.match(doc, /const readOnly = computed\(\(\) => !!props\.requestedVersion \|\| !!props\.shareId\)/)
  assert.match(doc, /if \(restore && !readOnly\.value\) \{[^}]*sessionStorage\.getItem\(draftKey\)/)
  assert.match(doc, /!dirty\.value \|\| readOnly\.value \|\| conflict\.value\) return/)
  assert.match(doc, /function persist\(\) \{\s*if \(!version\.value \|\| readOnly\.value \|\| loading\.value\) return/)
  assert.match(doc, /if \(!readOnly\.value && \(!restore \|\| \(saved && !dirty\.value\)\)\) \{\s*try \{ sessionStorage\.removeItem\(draftKey\)/)
  const preview = read('components/ResourceWorkbench.vue')
  assert.match(preview, /props.shareId \? await workSharing.spreadsheet/)
  assert.match(preview, /compact && !shareId/)
})
