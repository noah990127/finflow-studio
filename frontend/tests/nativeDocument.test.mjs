import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { isNativeDocument } from '../src/domain/nativeDocument.ts'

test('native document routing accepts Markdown names and formats only', () => {
  for (const name of ['report.md', 'REPORT.MARKDOWN']) assert.equal(isNativeDocument(name), true)
  assert.equal(isNativeDocument('report', 'text/markdown'), true)
  assert.equal(isNativeDocument('report.pdf'), false)
  assert.equal(isNativeDocument('report.html'), false)
})
test('both preview surfaces share the versioned document component', () => {
  for (const name of ['FilePreview', 'ResourceWorkbench']) {
    const source = readFileSync(new URL(`../src/components/${name}.vue`, import.meta.url), 'utf8')
    assert.match(source, /<NativeDocument/)
  }
})
test('editing saves expected versions, preserves drafts and warns on navigation', () => {
  const source = readFileSync(new URL('../src/components/NativeDocument.vue', import.meta.url), 'utf8')
  assert.match(source, /saveNativeDocument\(props.kind, props.resourceId, submitted, version.value\)/)
  assert.match(source, /sessionStorage.setItem/)
  assert.match(source, /beforeunload/)
  assert.match(source, /saved\.version\s*!==\s*doc\.version/)
  assert.match(source, /api\.nativeDocument\(props\.kind,\s*props\.resourceId,\s*saved\.version\)/)
  assert.match(source, /!dirty\.value \|\| readOnly\.value \|\| conflict\.value/)
})

test('Markdown process maps separate Mermaid fences from surrounding report text', async () => {
  const { markdownDiagramSections } = await import('../src/domain/nativeDocument.ts')
  const sections = markdownDiagramSections('# 流程图\n\n```mermaid\nflowchart TD\n A[申请] --> B[审批]\n```\n\n## 证据\n材料第 3 页\n')
  assert.deepEqual(sections.map(section => section.kind), ['markdown', 'mermaid', 'markdown'])
  assert.match(sections[1].source, /A\[申请\] --> B\[审批\]/)
  assert.equal(markdownDiagramSections('````text\n```mermaid\n示例\n```\n````').some(section => section.kind === 'mermaid'), false)
  const preview = readFileSync(new URL('../src/components/NativeDocument.vue', import.meta.url), 'utf8')
  assert.match(preview, /<DiagramPreview v-if="section.kind === 'mermaid'"/)
})

test('business knowledge is no longer an independent workbench tab', () => {
  const source = readFileSync(new URL('../src/views/ProjectWorkbench.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(source, /TacitWorkspace|title: '知识梳理'|kind: 'tacit'/)
})
