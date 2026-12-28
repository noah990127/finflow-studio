import test from 'node:test'
import assert from 'node:assert/strict'
import { updateView } from '../src/teamops/desktopUpdate.ts'

const now = Date.parse('2026-03-12T09:00:00Z')
const time = minutes => new Date(now - 60000 * minutes).toISOString()
const view = (phase, fields={}, device={}) => updateView({
  state:'ACTIVE', online:true, runtimeMode:'LOGIN', update:{phase, version:'v2', reportedAt:time(0), ...fields}, ...device,
},now)

test('no software status is inferred from presence or an unrecognized device', () => {
  for (const device of [{}, {online:true, state:'ACTIVE'}, {state:'REVOKED', update:{phase:'CURRENT'}}]) {
    assert.equal(updateView(device, now).label, '暂无更新信息')
  }
  assert.equal(view('CURRENT').label, '已是最新版本')
  assert.equal(view('UNPUBLISHED').notice,'')
  assert.equal(view('CURRENT',{}, {runtimeMode:'MANUAL'}).label,'本次运行不自动更新')
})
test('live progress and waiting are distinct from confirmed activation', () => {
  assert.equal(view('DOWNLOADING',{progress:43}).progress,43)
  for (const phase of ['DOWNLOADING','PREPARING','VERIFYING','WAITING','INSTALLING']) {
    assert.equal(view(phase).notice,'active')
    assert.equal(view(phase).updating,true)
  }
  assert.equal(view('INSTALLING',{}, {online:false}).switching,true)
  assert.equal(view('CHECKING').notice,'')
  const success = {updatedAt:time(6),updatedVersion:'v2'}
  assert.equal(view('UPDATED',success).notice,'success')
  assert.equal(view('CURRENT',success).notice,'success')
  assert.equal(view('CURRENT',{...success,updatedVersion:'v1'}).notice,'')
  assert.equal(view('CURRENT',{...success,updatedAt:time(721)}).notice,'')
  assert.equal(view('RETAINED',success).notice,'failure')
})
test('offline and stale data must not look like live progress', () => {
  for (const [phase,minutes] of [['CURRENT',421],['STARTED',10],['INSTALLING',4],['WAITING',18],['DOWNLOADING',33]]) {
    const result=view(phase,{reportedAt:time(minutes)})
    assert.equal(result.label,'更新状态待确认')
    assert.equal(result.notice,'')
  }
  const disconnected=view('DOWNLOADING',{progress:45},{online:false})
  assert.equal(disconnected.progress,null)
  assert.equal(disconnected.updating,false)
  assert.equal(disconnected.notice,'')
  for (const phase of ['CHECK_FAILED','DOWNLOAD_FAILED','VERIFY_FAILED','INSTALL_FAILED','SETUP_REQUIRED','INCOMPATIBLE']) {
    assert.equal(view(phase).notice,'failure')
    assert.ok(view(phase).detail)
  }
})

test('immediate checks require a live, eligible desktop and explicit server capability', () => {
  const ready = { updateControl:'READY' }
  assert.equal(view('CURRENT',{},ready).action,'立即检查更新')
  assert.equal(view('STARTED',{},ready).enabled,true)
  for (const state of [{}, {...ready,online:false}, {...ready,state:'REVOKED'}, {...ready,runtimeMode:'MANUAL'},
    {updateControl:'BUSY'}, {updateControl:'COOLDOWN'}]) {
    assert.equal(view('CURRENT',{},state).enabled,false)
  }
  for (const phase of ['CHECKING','DOWNLOADING','WAITING','INSTALLING','MANUAL','SETUP_REQUIRED']) {
    assert.equal(view(phase,{},ready).enabled,false)
  }
  const pending = view('DOWNLOAD_FAILED',{}, {updateControl:'PENDING'})
  assert.equal(pending.enabled,false)
  assert.equal(pending.updating,true)
  assert.equal(pending.label,'已请求检查，等待本机响应')
  const expired = view('CURRENT',{}, {updateControl:'EXPIRED'})
  assert.equal(expired.enabled,true)
  assert.equal(expired.action,'重试更新')
  assert.equal(expired.notice,'failure')
  for (const phase of ['CHECK_FAILED','DOWNLOAD_FAILED','VERIFY_FAILED','INSTALL_FAILED','RETAINED','INCOMPATIBLE','DEFERRED']) {
    assert.equal(view(phase,{},ready).action,'重试更新')
    assert.equal(view(phase,{},ready).enabled,true)
  }
})
