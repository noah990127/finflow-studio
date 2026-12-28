import assert from 'node:assert/strict'
import test from 'node:test'
import { browserDevice, browserGrant, requestsBrowser } from '../src/domain/crewBrowser.ts'
import { prepareCrewRun } from '../src/domain/agentCrewRun.ts'

const active = { mode: 'desktop', paired: true, unified: true, online: true, tenant: 'acme', device: 'mine' }
const device = { id: 'mine', state: 'ACTIVE', name: '员工电脑', online: true, grants: { browser: true, version: 7 } }
const tenants = [{ id: 'other', name: '其他团队' }, { id: 'acme', name: '本组织' }]
const grant = { tenantId: 'acme', deviceId: 'mine', grantVersion: 7, tools: ['BROWSER_FORM','BROWSER_SUBMIT'], url: 'https://portal.test/contact', confirmed: true }

test('one-time authorization requires the online unified browser device in the bound organization', () => {
  const expected = { tenantId: 'acme', deviceId: 'mine', grantVersion: 7, organization: '本组织', device: '员工电脑' }
  assert.deepEqual(browserDevice(active, tenants, [device]), expected)
  assert.deepEqual(browserDevice(active, tenants, [device], 'acme'), expected)
  assert.equal(browserDevice(active, tenants, [device], 'other'), undefined)
  assert.equal(browserDevice(active, [tenants[0]], [device]), undefined)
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
