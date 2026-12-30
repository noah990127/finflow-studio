import test from 'node:test'
import assert from 'node:assert/strict'
import { workspaceFile } from '../src/domain/deliverableFile.ts'
import { deliveryState, verificationBody, artifactPath, crewArtifacts, crewFile, crewSubmission, requestsCrewFile, appendIssue, suggestCrewBrief, canSubmitArtifact, sameTaskVersion, finalOutput, compareFigures, figureSummary, pendingCrewWrite, prepareCrewRun, stageStatus } from '../src/domain/agentCrewRun.ts'

test('a suggested brief preserves text, respects the limit and never creates tool permissions', () => {
  const task = '按原标准核查。\n'
  const compare = suggestCrewBrief(task, 2, 'team.get_overview', true)
  assert.ok(compare.next.startsWith(task))
  assert.match(compare.next, /同名列/)
  assert.equal(suggestCrewBrief(compare.next, 2, undefined, false), undefined)
  assert.equal(suggestCrewBrief('甲'.repeat(11999), 2, undefined, false), undefined)
  for (const [count, tool, team, expected] of [
    [0, undefined, false, '行动项'], [1, undefined, false, '原文'], [1, undefined, true, '验收标准'],
    [0, 'team.get_weekly_report', false, '周期'], [1, 'team.get_overview', true, '决策'],
    [0, 'project.get_objective_risks', true, '业务指标'],
  ]) {
    const result = suggestCrewBrief('', count, tool, team)
    assert.ok(result.next.includes(expected))
    assert.deepEqual(Object.keys(result), ['label', 'next'])
    assert.equal(suggestCrewBrief(result.next, count, tool, team), undefined)
  }
})

const first = { id: 'a', version: 2, name: '核对', roles: [{ name: '核对', instructions: '只核对原文' }] }
const last = { ...first, id: 'b', name: '整理' }
const busy = { status: 'RUNNING', completed: 1, total: 2, outputs: ['部分结果'], crew: { roles: [{}, {}] } }

test('only ordered versioned references and reviewed text go to inference', () => {
  assert.deepEqual(prepareCrewRun([last, first], '  核对用量\n  '), {
    members: [{ id: 'b', version: 2 }, { id: 'a', version: 2 }], input: '核对用量',
  })
  for (const members of [[], [first, first], [{ ...last, version: 0 }],
    Array.from({ length: 6 }, (_, i) => ({ ...first, id: String(i) }))]) {
    assert.equal(prepareCrewRun(members, '整理'), undefined)
  }
  for (const input of ['   ', '文\0字', '甲'.repeat(12001)]) assert.equal(prepareCrewRun([first], input), undefined)
  assert.equal(prepareCrewRun([first], '乙'.repeat(12000)).input.length, 12000)
})

test('a stopped or failed member leaves preceding work intact without reporting a final output', () => {
  const failed = { ...busy, status: 'FAILED' }
  const canceled = { ...busy, status: 'CANCELED' }
  assert.equal(stageStatus(failed, 0), '已完成')
  assert.equal(stageStatus(failed, 1), '未完成')
  assert.equal(stageStatus(canceled, 1), '未执行')
  assert.equal(stageStatus(busy, 1), '处理中')
  assert.equal(stageStatus({ ...busy, completed: 0 }, 1), '等待中')
  const done = { ...busy, status: 'SUCCEEDED', completed: 2 }
  for (const item of [undefined, busy, failed, canceled, done, { ...done, outputs: ['a', ' '] }]) {
    assert.equal(finalOutput(item), '')
  }
  assert.equal(finalOutput({ ...done, outputs: ['依据', '最终结果'] }), '最终结果')
})

test('appending protects the existing draft, counts the separator and detects duplicate inserts', () => {
  assert.equal(appendIssue('', 'a'.repeat(60000)), '')
  assert.equal(appendIssue('a'.repeat(59997), 'b'), '')
  assert.match(appendIssue('a'.repeat(59998), 'b'), /60000/)
  assert.match(appendIssue('摘要\n\n结果', '结果'), /已在/)
  assert.match(appendIssue('结果', '结果'), /已在/)
})

test('ambiguous posts reuse one id until acknowledged and stale acknowledgements cannot clear newer retries', () => {
  let next = 0
  const keys = pendingCrewWrite(() => 'id-' + ++next)
  const start = { action: 'start', command: prepareCrewRun([first, last], '整理') }
  assert.equal(keys.id(start), 'id-1')
  assert.equal(keys.id({ ...start }), 'id-1')
  const retry = { action: 'retry', path: 'prior' }
  assert.equal(keys.id(retry), 'id-2')
  keys.acknowledge('id-1')
  assert.equal(keys.id(retry), 'id-2')
  keys.acknowledge('id-2')
  assert.equal(keys.id(retry), 'id-3')
})

test('new numbers prompt review without flagging list markers, width or thousands formatting', () => {
  const newFigures = (input, output) => compareFigures(input, output).added
  assert.deepEqual(newFigures('已复核 4 份，另有 2 份', '1. 已复核４份\n2. 另有2份\n共6份。总计6份'), ['6份'])
  assert.deepEqual(newFigures('预算 3,200 元，实际 7.5％', '预算3200元，实际 7.5%'), [])
  assert.deepEqual(newFigures('减少 3 万元', '减少3亿元，增幅 -2.5%'), ['3亿元', '-2.5%'])
  assert.deepEqual(newFigures('2026年11月12日', '2026年12月12日'), ['12月'])
  assert.deepEqual(newFigures('12人', '2人已参与。另有 5 人'), ['2人', '5人'])
})

test('task metadata does not introduce six spurious missing quantities for an ISO deadline', () => {
  for (const due of ['2026-12-17T03:14:32.146239Z', '2026-12-17T11:14+08:00']) {
    const context = '任务说明　预算 4 万元\n截止时间　' + due + '\n验收标准　提交 2 份'
    assert.deepEqual(compareFigures(context, '预算 4 万元'), { added: [], omitted: ['2份'] })
  }
})

test('table amounts support results without flagging unrelated IDs or raw rows as missing', () => {
  const data = '合计 42.75\n编号,金额\nREQ-757,20\nREQ-212,22.75'
  assert.deepEqual(compareFigures('报告采购金额', '合计42.75', data), { added: [], omitted: [] })
  assert.deepEqual(compareFigures('核对 2 份', '合计43.75', data), { added: ['43.75'], omitted: ['2份'] })
})

test('show omissions even when the remaining figures are correct and keep reviews compact', () => {
  assert.deepEqual(compareFigures('已核对 4 份，另有 2 份', '剩余2份'), { added: [], omitted: ['4份'] })
  assert.deepEqual(compareFigures('计划 3 万元', '计划3亿元'), { added: ['3亿元'], omitted: ['3万元'] })
  assert.deepEqual(compareFigures('总额100元', '总额 100 元'), { added: [], omitted: [] })
  assert.equal(figureSummary(['10%', '20%', '30%', '40%', '50%']), '10%、20%、30%、40% 等 5 项')
  assert.ok(figureSummary(['1'.repeat(4000)]).length <= 24)
})

const task = { tenantId: 'org', taskId: 'task', title: '团队要求', version: 4 }
const source = { id: 'file', version: 2, name: '私人资料.csv', text: '不在请求中传文件内容' }

test('tool access is opt-in, with only the explicitly selected file version in the request', () => {
  assert.ok(!('work' in prepareCrewRun([first], '整理')))
  assert.deepEqual(prepareCrewRun([first], '整理', {}).work, {})
  assert.deepEqual(prepareCrewRun([first], '整理', { source }).work, { source: { id: 'file', version: 2 } })
  for (const version of [0, null, 1.5, NaN, -1, Number.MAX_SAFE_INTEGER + 1]) {
    assert.equal(prepareCrewRun([first], '整理', { source: { ...source, version } }), undefined)
    assert.equal(prepareCrewRun([first], '整理', { target: { ...task, version } }), undefined)
  }
  assert.equal(prepareCrewRun([first], '整理', { source: { ...source, id: '' } }), undefined)
  assert.equal(prepareCrewRun([first], '整理', { autoSubmit: true }), undefined)
})

test('team work defaults to review. A distinct request is required for an automatic submission grant', () => {
  const ref = { tenantId: 'org', taskId: 'task', version: 4 }
  const body = prepareCrewRun([first], '整理', { source, target: task })
  assert.deepEqual(body.work, { source: { id: 'file', version: 2 }, target: { ...ref, mode: 'REVIEW' } })
  const automatic = prepareCrewRun([first], '整理', { source, target: task, autoSubmit: true })
  assert.deepEqual(automatic.work.target, { ...ref, mode: 'SUBMIT' })
  assert.equal(prepareCrewRun([first], '整理', { target: task, autoSubmit: 'true' }).work.target.mode, 'REVIEW')
  let sequence = 0
  const ids = pendingCrewWrite(() => ++sequence)
  assert.notEqual(ids.id(body), ids.id(automatic))
  assert.notEqual(ids.id(body), ids.id(prepareCrewRun([first], '整理', { target: task })))
})

test('only explicit deliverable requests suggest enabling personal file tools', () => {
  for (const text of ['请生成 Excel 表格', '帮我做个PPT', '用 Word 交付', '生成一份 PDF', 'create an Excel workbook', '写成演示文稿', '生成一份费用明细表', '请制作汇报材料', 'create a slide deck'])
    assert.ok(requestsCrewFile(text), text)
  for (const text of ['查阅 Excel', '核对两笔金额', '不要生成 Word 文件', 'tell me how Excel works', 'do not export a PDF', 'generate passwords', 'create an excellent review'])
    assert.equal(requestsCrewFile(text), false, text)
})

test('file names and labels follow the artifact metadata, including historical Word outputs', () => {
  for (const [format, label] of Object.entries({ docx: 'Word', pptx: 'PPT', xlsx: 'Excel', pdf: 'PDF' })) {
    const name = '核对成果.' + format
    assert.deepEqual(crewFile({ name: '核对成果', format }), { format, label, name })
    assert.deepEqual(crewFile({ name, format }), { format, label, name })
  }
  const monthly = { resourceType: 'DELIVERABLE', name: '2026.01 月报', mediaType: 'xlsx' }
  assert.equal(workspaceFile(monthly).name, '2026.01 月报.xlsx')
  assert.equal(workspaceFile({ ...monthly, resourceType: 'DATA_FILE' }), undefined)
  assert.equal(workspaceFile({ ...monthly, mediaType: 'markdown' }), undefined)
  assert.equal(crewFile({ name: '历史成果' }).name, '历史成果.docx')
  for (const output of [{ name: '旧成果.xlsx', format: 'docx' }, { name: 'result', format: 'xlsm' },
    { name: 'file', format: '__proto__' }, { name: '../outside' }, { name: '  ' }])
    assert.equal(crewFile(output), undefined)
})

test('a batch downloads by ordered zero-based index and can only be submitted as a whole', () => {
  const artifacts = ['xlsx', 'pptx', 'pdf', 'docx'].map((format, i) => ({
    resourceId: 'result-' + i, projectId: 'mine', version: i + 1, checksum: 'sha256:' + String(i).repeat(64), name: '研发费用', format,
  }))
  const output = artifacts[0]
  const files = crewArtifacts({ output, artifacts })
  assert.deepEqual(files.map(file => file.name), ['研发费用.xlsx','研发费用.pptx','研发费用.pdf','研发费用.docx'])
  assert.deepEqual(crewSubmission(files), {
    action: 'submit-files', body: { confirmed: true,
      reviewedArtifacts: artifacts.map(({ resourceId, version, checksum }) => ({ resourceId, version, checksum })) },
  })
  for (const artifacts of [undefined, [], [output]]) {
    const single = crewArtifacts({ output, artifacts })
    assert.equal(single.length, 1)
    assert.deepEqual(crewSubmission(single), { action: 'submit', body: { confirmed: true } })
  }
  assert.equal(artifactPath('/run', 0, 1), '/run/artifact')
  assert.equal(artifactPath('/run', 0, 4), '/run/artifact?index=0')
  assert.equal(artifactPath('/run', 3, 4), '/run/artifact?index=3')
  assert.equal(artifactPath('/run', 4, 4), '')
  assert.equal(artifactPath('/run', -1, 4), '')
  assert.equal(crewSubmission([]), undefined)
  for (const malformed of [artifacts.slice(1), [...artifacts, output], [output, null], {}, [output, output],
    [output, { ...artifacts[1], checksum: 'sha256:wrong' }], [output, { ...artifacts[1], resourceId: output.resourceId }],
    [output, { ...artifacts[1], format: 'html' }], [output, { ...artifacts[1], version: 0 }],
    [output, { ...artifacts[1], projectId: 'other' }], [output, { ...artifacts[1], format: output.format }],
    [{ ...output, version: 2 }, artifacts[1]]]) {
    assert.deepEqual(crewArtifacts({ output, artifacts: malformed }), [])
  }
})

test('a completed artifact can only be submitted from its current team task and not after submission', () => {
  const file = { resourceId: 'r', checksum: 'sha256:' + 'a'.repeat(64), version: 1 }
  const work = { output: { name: '成果.docx', ...file }, submitted: false, target: { ...task, mode: 'REVIEW' },
    deliveryCheck: { state: 'CLEAR', files: [file], issues: [] } }
  const complete = { ...busy, status: 'SUCCEEDED', completed: 2, outputs: ['初稿', '结论'], work }
  assert.equal(canSubmitArtifact(task, complete), true)
  for (const format of ['docx', 'pptx', 'xlsx', 'pdf'])
    assert.equal(canSubmitArtifact(task, { ...complete, work: { ...work, output: { name: '成果', ...file, format } } }), true)
  assert.equal(canSubmitArtifact(task, { ...complete, work: { ...work, output: { name: '成果', format: 'xlsm' } } }), false)
  assert.equal(canSubmitArtifact(task, { ...complete, work: { ...work, target: { ...task, mode: 'SUBMIT' } } }), true)
  for (const bound of [undefined, { ...task, tenantId: 'other' }, { ...task, taskId: 'next' }, { ...task, version: 5 }]) {
    assert.equal(sameTaskVersion(task, bound), false)
    assert.equal(canSubmitArtifact(bound, complete), false)
  }
  for (const changes of [{ submitted: true }, { output: undefined }, { target: undefined }]) {
    assert.equal(canSubmitArtifact(task, { ...complete, work: { ...work, ...changes } }), false)
  }
  for (const status of ['RUNNING', 'FAILED', 'CANCELED']) {
    assert.equal(canSubmitArtifact(task, { ...complete, status }), false)
  }
  assert.equal(canSubmitArtifact(undefined, { ...complete, work: { ...work, target: undefined } }), false)
})

test('team statistics require one explicit project and never serialize display data or server receipts', () => {
  const report = { tenantId: 'tenant', projectId: 'project', version: 4, access: 'MEMBER', tool: 'team.get_overview' }
  const target = { tenantId: 'tenant', taskId: 'task', title: '方案', version: 2 }
  for (const tool of ['team.get_overview', 'team.get_weekly_report', 'project.get_objective_risks']) {
    const selected = { ...report, tool, projectName: '标题', traceId: 'unknown', actor: 'somebody', text: '无权附带' }
    const personal = prepareCrewRun([first], '核对数据', { report: selected, receipt: {} })
    assert.deepEqual(personal.work, { report: { ...report, tool } })
    const team = prepareCrewRun([first], '核对数据', { target, report: selected })
    assert.deepEqual(team.work.report, { ...report, tool })
    assert.equal(team.work.target.mode, 'REVIEW')
    assert.equal(prepareCrewRun([first], '直接提交', { target, report: selected, autoSubmit: true }), undefined)
  }
  for (const patch of [{ tenantId: '' }, { tenantId: 'other' }, { projectId: '' }, { projectId: '~' },
    { version: 0 }, { access: 'ADMIN' }, { tool: 'task.create_draft' }, { tool: 'task.get' }]) {
    assert.equal(prepareCrewRun([first], '核对数据', { target, report: { ...report, ...patch } }), undefined)
  }
  assert.deepEqual(prepareCrewRun([first], '不读取项目', {}).work, {})
})

test('multi-source work pins order and versions, drops private labels and requires reviewed delivery', () => {
  const files = ['a', 'b', 'c', 'd'].map((id, i) => ({ id, version: i + 1, name: '私有' + i, text: '不可由客户端提供' }))
  const target = { tenantId: 'tenant', taskId: 'task', title: '交叉核对', version: 2 }
  const prepare = options => prepareCrewRun([first], '综合交付', options)
  assert.deepEqual(prepare({ sources: [] }).work, {})
  assert.deepEqual(prepare({ sources: files.slice(0, 1) }).work, { source: { id: 'a', version: 1 } })
  assert.deepEqual(prepare({ sources: [files[2], files[0]] }).work, {
    sources: [{ id: 'c', version: 3 }, { id: 'a', version: 1 }],
  })
  const typed = prepare({ sources: files, target }).work
  assert.equal(typed.sources.length, 4)
  assert.equal(typed.target.mode, 'REVIEW')
  assert.deepEqual(typed.sources[3], { id: 'd', version: 4 })
  for (const options of [
    { source: files[0], sources: files }, { sources: files, target, autoSubmit: true },
    { sources: [...files, { id: 'e', version: 1 }] }, { sources: [files[0], { id: 'a', version: 2 }] },
    { sources: [files[0], { id: '', version: 3 }] }, { sources: [files[0], { id: 'b', version: 0 }] },
  ]) assert.equal(prepare(options), undefined)
})

test('handoff is an explicit, revision-bound task read and never enables automatic delivery', () => {
  const target = { tenantId: 'tenant', taskId: 'task', version: 8, title: '核验' }
  const handoff = 'f'.repeat(64)
  const prepare = options => prepareCrewRun([first], '核验', options)
  assert.deepEqual(prepare({ target, handoff }).work.target,
    { tenantId: 'tenant', taskId: 'task', version: 8, mode: 'REVIEW', handoff })
  assert.equal('handoff' in prepare({ target: { ...target, handoff } }).work.target, false)
  for (const option of [{ handoff }, { target, handoff: true }, { target, handoff: 'bad' },
    { target, handoff, autoSubmit: true }, { target, handoff, browser: null },
    { target, handoff, connections: null }, { target, handoff, report: {} }]) assert.equal(prepare(option), undefined)
})

test('only an owner verification on the exact reviewed set can make a flagged artifact eligible', () => {
  const file = { resourceId: 'r', checksum: 'sha256:' + 'a'.repeat(64), version: 1 }
  const review = { state: 'CHECK', files: [file], issues: ['金额需核对'] }
  const work = { output: { name: '成果.docx', ...file }, submitted: false, target: { ...task, mode: 'REVIEW' }, deliveryCheck: review }
  const complete = { ...busy, status: 'SUCCEEDED', completed: 2, outputs: ['初稿', '结论'], work }
  const note = '按六月对账单核实回款八万元'
  assert.deepEqual(verificationBody(work, note), { files: [file], note })
  for (const text of ['', '已确认', '已核对已核对', '均已核实无误', '测试测试测试', '00000000', '仍然待核实金额', '我'.repeat(501)])
    assert.equal(verificationBody(work, text), undefined)
  for (const check of [undefined, review, { ...review, state: 'BLOCKED' }, { ...review, state: 'CLEAR' },
    { ...review, state: 'VERIFIED' }, { ...review, state: 'VERIFIED', note, verifiedAt: 'today', files: [{ ...file, version: 2 }] }]) {
    assert.equal(canSubmitArtifact(task, { ...complete, work: { ...work, deliveryCheck: check } }), false)
  }
  assert.equal(deliveryState({ ...work, deliveryCheck: { ...review, files: [] } }), 'UNKNOWN')
  assert.equal(verificationBody({ ...work, deliveryCheck: { ...review, state: 'BLOCKED' } }, note), undefined)
  const verified = { ...review, state: 'VERIFIED', note, verifiedAt: '2026-12-01T12:00:00Z' }
  assert.equal(canSubmitArtifact(task, { ...complete, work: { ...work, deliveryCheck: verified } }), true)
})
