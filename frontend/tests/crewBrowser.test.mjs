import assert from 'node:assert/strict'
import test from 'node:test'
import { browserActions, browserDevice, browserGrant, browserExample, changeGoalMode, suggestedBrowserPage, desktopConfirmation, missingBrowserPermission, requestsBrowser } from '../src/domain/crewBrowser.ts'
import { prepareCrewRun } from '../src/domain/agentCrewRun.ts'

const active = { mode: 'desktop', paired: true, unified: true, online: true, tenant: 'personal', device: 'mine' }
const device = { id: 'mine', state: 'ACTIVE', name: '员工电脑', online: true, grants: { browser: true, version: 7 } }
const tenants = [{ id: 'personal', name: '个人工作台' }, { id: 'other', name: '其他团队' }, { id: 'acme', name: '本组织' }]
const grant = { tenantId: 'acme', deviceId: 'mine', grantVersion: 7, tools: ['BROWSER_FORM','BROWSER_SUBMIT'], url: 'https://portal.test/contact', confirmed: true }

test('one-time authorization requires the online unified browser device in the bound organization', () => {
  const expected = { tenantId: 'acme', deviceId: 'mine', grantVersion: 7, organization: '本组织', device: '员工电脑' }
  assert.deepEqual(browserDevice(active, tenants, [device]), { ...expected, tenantId: 'personal', organization: '个人工作台' })
  assert.deepEqual(browserDevice(active, tenants, [device], 'acme'), expected)
  assert.equal(browserDevice(active, tenants, [device], 'other').tenantId, 'other')
  assert.equal(browserDevice(active, [tenants[0]], [device], 'acme'), undefined)
  assert.equal(browserDevice(active, [tenants[1]], [device]), undefined)
  assert.equal(browserDevice({ ...active, tenant: 'acme' }, tenants, [device], 'acme'), undefined)
  for (const change of [{ mode: 'server' }, { unified: false }, { paired: false }, { online: false }, { device: 'other' }])
    assert.equal(browserDevice({ ...active, ...change }, tenants, [device]), undefined)
  for (const change of [{ online: false }, { grants: undefined }, { grants: { browser: false, version: 7 } },
    { grants: { browser: true } }, { grants: { browser: true, version: 0 } }, { state: 'REVOKED' }])
    assert.equal(browserDevice(active, tenants, [{ ...device, ...change }]), undefined)
})

test('the crew request includes only a single approved page and explicit operation set', () => {
  assert.deepEqual(browserGrant({ ...grant, account: 'unused', device: 'not-sent' }), grant)
  assert.ok(requestsBrowser('请在本机浏览器下载文件'))
  assert.ok(requestsBrowser('填写表单'))
  assert.equal(requestsBrowser('整理周会纪要'), false)
  assert.equal(browserGrant(grant, 'other'), undefined)
  for (const change of [{ confirmed: false }, { deviceId: undefined }, { deviceId: 'bad/identifier' },
    { grantVersion: undefined }, { grantVersion: 0 }, { grantVersion: 1.25 }, { grantVersion: 2147483648 }, { tools: [] }, { tools: ['BROWSER_SUBMIT'] },
    { tools: ['MAIL'] }, { tools: ['BROWSER', 'BROWSER'] }, { tools: ['BROWSER','UPLOAD'] },
    { url: 'https://portal.test/a?token=private' }, { url: 'http://portal.test/report' }])
    assert.equal(browserGrant({ ...grant, ...change }), undefined)
  for (const key of ['BROWSER','BROWSER_FORM','BROWSER_DOWNLOAD'])
    assert.deepEqual(browserGrant({ ...grant, tools: [key] }).tools, [key])
})

test('manual personal, team and WeTask runs bind the same browser contract without automatic submission', () => {
  const make = options => prepareCrewRun([{ id: 'one', version: 1 }], '填写表单并申请提交表单', options)
  const target = { tenantId: 'acme', taskId: 't', version: 9 }
  const browser = { ...grant, privateMetadata: true }
  assert.deepEqual(make({}).work, {})
  const long = '填写表单'.repeat(1200)
  assert.equal(prepareCrewRun([{ id: 'one', version: 1 }], long, { browser }), undefined)
  assert.equal(prepareCrewRun([{ id: 'one', version: 1 }], long, {}).input, long)
  assert.deepEqual(make({ browser }).work, { browser: grant })
  assert.deepEqual(make({ browser, target }).work, { browser: grant, target: { ...target, mode: 'REVIEW' } })
  assert.deepEqual(make({ browser, wetaskVersion: 4, wetaskTenantId: 'acme' }).work, { browser: grant, wetaskVersion: 4 })
  for (const options of [{ browser: null }, { browser, target, autoSubmit: true },
    { browser, target: { ...target, tenantId: 'other' } }, { browser, wetaskVersion: 4 },
    { browser, wetaskVersion: 4, wetaskTenantId: 'other' }, { browser, report: {
      tenantId: 'other', projectId: 'project', version: 1, access: 'MEMBER', tool: 'team.get_weekly_report',
    } }]) assert.equal(make(options), undefined)
})

test('all browser permission combinations keep capabilities separate and examples within their grants', () => {
  const capabilities = ['BROWSER', ...browserActions.map(a => a.key)]
  assert.deepEqual(capabilities, ['BROWSER','BROWSER_DOWNLOAD','BROWSER_FORM','BROWSER_SUBMIT','BROWSER_INTERACT','BROWSER_UPLOAD','BROWSER_GOAL'])
  for (let mask = 0; mask < 2 ** capabilities.length; mask++) {
    const tools = capabilities.filter((_, i) => mask & (1 << i))
    const has = key => tools.includes(key)
    const invalid = (has('BROWSER_SUBMIT') && !has('BROWSER_FORM')) ||
      (has('BROWSER_UPLOAD') && !has('BROWSER_INTERACT') && !has('BROWSER_GOAL')) ||
      (has('BROWSER_INTERACT') && has('BROWSER_GOAL'))
    const result = browserGrant({ ...grant, tools: [...tools].reverse(), path: '/private', script: 'ignore' })
    const example = browserExample(tools)
    if (invalid || !tools.length) {
      assert.equal(result, undefined)
      assert.equal(example, '')
      continue
    }
    assert.deepEqual(result, { ...grant, tools })
    if (has('BROWSER_GOAL')) {
      assert.ok(requestsBrowser(example))
      assert.match(example, /项目门户/)
      if (has('BROWSER_DOWNLOAD')) assert.match(example, /下载两份/)
      if (has('BROWSER_UPLOAD')) assert.match(example, /上传我选定的两份/)
      assert.doesNotMatch(example, /点击|下一页|搜索：|\n/)
      for (const [verb,key] of [['填写','FORM'],['下载','DOWNLOAD'],['上传','UPLOAD'],['提交','SUBMIT']])
        assert.equal(example.includes(verb), has('BROWSER_' + key), example)
      continue
    }
    if (!has('BROWSER_INTERACT')) {
      assert.equal(example, '')
      continue
    }
    assert.ok(requestsBrowser(example))
    assert.equal(example.includes('读取页面'), has('BROWSER'))
    assert.equal(example.includes('下载文件：'), has('BROWSER_DOWNLOAD'))
    assert.equal(example.includes('填写 '), has('BROWSER_FORM'))
    assert.equal(example.includes('上传文件：'), has('BROWSER_UPLOAD'))
    assert.equal(example.includes('提交表单：'), has('BROWSER_SUBMIT'))
    if (has('BROWSER_SUBMIT')) assert.match(example, /提交表单：保存$/)
  }
})

test('removing interaction revokes upload while preserving separate form and ticket permissions', () => {
  const remaining = ['WETASK', 'BROWSER_UPLOAD', 'BROWSER_FORM', 'BROWSER_SUBMIT']
  assert.deepEqual(remaining.filter(t => !missingBrowserPermission(t, remaining)), ['WETASK','BROWSER_FORM','BROWSER_SUBMIT'])
  assert.equal(missingBrowserPermission('BROWSER_SUBMIT', ['BROWSER_INTERACT','BROWSER_UPLOAD']), true)
  assert.equal(browserExample(['BROWSER_INTERACT','BROWSER_UPLOAD']), '上传文件：项目附件')
  assert.match(desktopConfirmation(['BROWSER_UPLOAD']), /选择文件/)
  assert.match(desktopConfirmation(['BROWSER_INTERACT']), /本机/)
  assert.equal(desktopConfirmation(['BROWSER']), '')
})

test('a typed browser action reveals the consent panel, without creating any grant', () => {
  for (const text of ['搜索 项目名称：星云','点击：项目列表','下一页','向下滚动','等待：加载完成',
    '上传文件：项目附件','下载文件：导出明细','选择 阶段：验收','取消勾选：可选','请填写 项目名称：星云']) {
    assert.equal(requestsBrowser(text), true, text)
    assert.deepEqual(prepareCrewRun([{ id: 'one', version: 1 }], text, {}).work, {})
  }
  for (const text of ['搜索星云邮件', '请审核上传文件的内容', '生成 PPT 下一页的摘要'])
    assert.equal(requestsBrowser(text), false)
})

test('one-time browser consent preserves the exact hash route only with explicit interaction authority', () => {
  const url = 'https://portal.test/workspace/#/projects/weekly'
  const approved = { ...grant, tools: ['BROWSER_INTERACT'], url }
  assert.deepEqual(browserGrant(approved), approved)
  assert.equal(browserGrant({ ...approved, tools: ['BROWSER'] }), undefined)
  assert.equal(browserGrant({ ...approved, tools: ['BROWSER_FORM','BROWSER_SUBMIT'] }), undefined)
  assert.equal(browserGrant({ ...approved, tools: ['BROWSER_DOWNLOAD'] }), undefined)
  assert.equal(browserGrant({ ...approved, tools: ['BROWSER_UPLOAD'] }), undefined)
  const options = { browser: approved, wetaskVersion: 7, wetaskTenantId: 'acme' }
  assert.deepEqual(prepareCrewRun([{ id: 'one', version: 1 }], '搜索：星云', options).work.browser, approved)
  for (const suffix of ['?', '/..', '//etc', '#/other', '%26', '/delete', '/submit.html'])
    assert.equal(browserGrant({ ...approved, url: url + suffix }), undefined)
})

test('goals preserve short user requests across personal, team and WeTask delegations', () => {
  const input = '查清星云项目本周的延期原因，给我一份简报。'
  const browser = { ...grant, tools: ['BROWSER_GOAL'], url: 'https://portal.test/#/weekly' }
  const target = { tenantId: 'acme', taskId: 't', version: 4 }
  for (const options of [{}, { target }, { wetaskVersion: 12, wetaskTenantId: 'acme' }]) {
    const request = prepareCrewRun([{ id: 'alice', version: 1 }], input, { ...options, browser })
    assert.equal(request.input, input)
    assert.deepEqual(request.work.browser, browser)
    if (options.target) assert.equal(request.work.target.mode, 'REVIEW')
  }
  assert.ok(requestsBrowser('查一下门户里星云项目的主要风险，给我一份周报'))
  assert.match(desktopConfirmation(browser.tools), /在线/)
})

test('switching goal mode drops prior browser grants but retains separately granted connectors', () => {
  const browserUrl = 'https://portal.test/weekly'
  const draft = { tools: ['MAIL','BROWSER','BROWSER_FORM','BROWSER_SUBMIT','BROWSER_INTERACT','BROWSER_UPLOAD'], browserUrl }
  const enabled = changeGoalMode(draft, true, 'https://new.test/report')
  assert.deepEqual(enabled, { tools: ['MAIL','BROWSER_GOAL'], browserUrl })
  enabled.tools.push('BROWSER_DOWNLOAD', 'BROWSER_UPLOAD')
  assert.deepEqual(changeGoalMode(enabled, false), { tools: ['MAIL'], browserUrl })
  assert.equal(draft.tools.includes('BROWSER_GOAL'), false)
})

test('a goal can reuse exactly one unambiguous HTTPS URL only on opt-in', () => {
  const url = 'https://portal.test/week#/reports'
  const empty = { tools: [], browserUrl: '' }
  assert.equal(suggestedBrowserPage('请从' + url + '，找出本周的主要风险。'), url)
  assert.deepEqual(changeGoalMode(empty, true, url), { tools: ['BROWSER_GOAL'], browserUrl: url })
  assert.deepEqual(changeGoalMode(empty, false, url), empty)
  for (const text of ['', url + ' ' + url, 'http://portal.test', url + '?account=123', url + '/delete',
    'https://employee:pw@portal.test/report', 'javascript:' + url, 'https://example.com?q=' + url, url + '%2fsecret']) {
    assert.equal(suggestedBrowserPage(text), '', text)
  }
})
