import test from 'node:test'
import assert from 'node:assert/strict'
import { updateRequest, updateRevision, updateView } from '../src/teamops/desktopUpdate.ts'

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
  assert.equal(view('CURRENT',{}, {runtimeMode:'MANUAL'}).label,'本次运行不检查更新')
})
test('live progress and waiting are distinct from confirmed activation', () => {
  assert.equal(view('DOWNLOADING',{progress:43}).progress,43)
  for (const phase of ['DOWNLOADING','PREPARING','VERIFYING','WAITING','INSTALLING']) {
    assert.equal(view(phase).notice,'active')
    assert.equal(view(phase).updating,true)
  }
  assert.equal(view('INSTALLING',{}, {online:false}).switching,true)
  assert.equal(view('CHECKING').notice,'active')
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

test('only a recent offline restart gets bounded recovery, never an install or a success receipt', () => {
  for (const phase of ['INSTALLING', 'WAITING']) {
    const waiting = view(phase, {reportedAt:time(4)}, {online:false, updateControl:'READY'})
    assert.equal(waiting.notice, 'recovering')
    assert.equal(waiting.recovering, true)
    assert.equal(waiting.switching, false)
    assert.equal(waiting.updating, false)
    assert.equal(waiting.install, false)
    assert.equal(waiting.enabled, false)
    assert.equal(waiting.progress, null)
    assert.match(waiting.detail, /无需重新配对/)
    for (const {minutes, device} of [
      {minutes:16, device:{online:false}},
      {minutes:5, device:{online:true}},
      {minutes:5, device:{online:false, state:'REVOKED'}},
    ]) {
      const ended = view(phase, {reportedAt:time(minutes)}, device)
      assert.equal(ended.recovering, false)
      assert.equal(ended.notice, '')
    }
  }
  for (const phase of ['DOWNLOADING','PREPARING','AVAILABLE','CURRENT','UPDATED']) {
    assert.equal(view(phase,{reportedAt:time(4)},{online:false}).recovering,false)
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
  assert.equal(pending.label,'请求已发送，等待助手响应')
  const expired = view('CURRENT',{}, {updateControl:'EXPIRED'})
  assert.equal(expired.enabled,true)
  assert.equal(expired.action,'重新检查')
  assert.equal(expired.notice,'failure')
  for (const phase of ['CHECK_FAILED','DOWNLOAD_FAILED','VERIFY_FAILED','INSTALL_FAILED','RETAINED','INCOMPATIBLE','DEFERRED']) {
    assert.equal(view(phase,{},ready).action,'重新检查')
    assert.equal(view(phase,{},ready).enabled,true)
  }
})

test('only fresh measured bytes produce a download ETA, and no ETA leaks into installation', () => {
  const sample = { progress: 40, downloadedBytes: 4096, totalBytes: 10240, bytesPerSecond: 1024 }
  const live = view('DOWNLOADING',sample)
  assert.equal(live.transfer.amount,'4.0 KiB / 10.0 KiB · 1.0 KiB/s')
  assert.equal(live.transfer.estimate,'下载约剩 6 秒')
  assert.equal(live.step,0)
  assert.match(view('DOWNLOADING',{...sample,bytesPerSecond:0}).transfer.estimate,/待估算/)
  assert.match(view('DOWNLOADING',{...sample,reportedAt:time(1)}).transfer.estimate,/等待助手/)
  assert.equal(view('DOWNLOADING',{progress:45}).transfer.estimate,'暂时无法估算下载时间')
  for (const phase of ['WAITING','PREPARING','VERIFYING','INSTALLING','CURRENT','UPDATED','RETAINED']) {
    assert.equal(view(phase,sample).transfer,null)
  }
  assert.equal(view('DOWNLOADING',sample,{online:false}).transfer,null)
  assert.equal(view('DOWNLOADING',sample,{state:'REVOKED'}).transfer,null)
  const stopping = view('WAITING',{phaseStartedAt:time(1)},{online:false})
  assert.equal(stopping.step,3)
  assert.equal(stopping.switching,true)
  assert.match(stopping.label,/停止助手任务/)
  assert.match(stopping.elapsed,/1 分钟/)
  assert.doesNotMatch(stopping.detail,/任务结束后|等待时限/)
})
test('background check windows are explicit estimates and require fresh eligible telemetry', () => {
  for (const phase of ['CURRENT','STARTED','DOWNLOAD_FAILED','UPDATED']) {
    assert.match(view(phase).nextCheck,/预计/)
    assert.equal(view(phase,{}, {runtimeMode:'MANUAL'}).nextCheck,'')
    assert.equal(view(phase,{}, {online:false}).nextCheck,'')
    assert.equal(view(phase,{}, {updateControl:'PENDING'}).nextCheck,'')
  }
  for (const phase of ['DOWNLOADING','WAITING','SETUP_REQUIRED','INSTALLING']) assert.equal(view(phase).nextCheck,'')
})

const offer = 'a'.repeat(64)
const available = {
  id:'dev/A', fingerprint:'same', online:true, state:'ACTIVE', runtimeMode:'LOGIN', updateControl:'READY',
  update:{phase:'AVAILABLE', offer, reportedAt:time(0)},
}

test('available is a non-installing notice with an explicit action for the exact release', () => {
  for (const control of ['READY', 'COOLDOWN', 'EXPIRED']) {
    const device = {...available, updateControl:control}
    const state = updateView(device, now)
    assert.equal(state.action,'立即更新')
    assert.equal(state.notice,'available')
    assert.equal(state.enabled,true)
    assert.equal(state.updating,false)
    assert.equal(state.step,-1)
    assert.match(state.detail,/保存工作/)
    assert.match(state.detail,/结束.*任务/)
    assert.match(state.detail,/不会撤销/)
    assert.equal(updateRequest(device,updateRevision(device),null,now),undefined)
    assert.equal(updateRequest(device,updateRevision(device),'b'.repeat(64),now),undefined)
    assert.deepEqual(updateRequest(device,updateRevision(device),offer,now), {
      path:'/devices/dev%2FA/update/install',body:{confirmed:true,fingerprint:'same',offer},
    })
  }
})
test('no stale offer, absent capability, user switch or busy device permits installation', () => {
  for (const overrides of [{state:'REVOKED'},{state:'PENDING'},{online:false},{runtimeMode:'MANUAL'},
    {updateControl:undefined},{updateControl:'PENDING'},{updateControl:'BUSY'},{fingerprint:''},
    {update:{...available.update, reportedAt:time(721)}},{update:{...available.update, phase:'CURRENT'}}]) {
    assert.equal(updateRequest({...available,...overrides},updateRevision(available),offer,now),undefined)
  }
  for (const value of [undefined,'','g'.repeat(64),'A'.repeat(64),'a'.repeat(63)]) {
    const device = {...available,update:{...available.update,offer:value}}
    assert.equal(updateView(device,now).install,false)
    assert.equal(updateRequest(device,updateRevision(device),value,now),undefined)
  }
})
test('ordinary checks and post-failure retries have no package approval even if a poll arrives mid-click', () => {
  for (const phase of ['CURRENT','CHECK_FAILED','DOWNLOAD_FAILED','INSTALL_FAILED','RETAINED','VERIFY_FAILED']) {
    const device = {...available,update:{...available.update,phase}}
    assert.equal(updateView(device,now).install,false)
    assert.equal(updateRequest(device,updateRevision(device),offer,now),undefined)
    assert.deepEqual(updateRequest(device,updateRevision(device),null,now), {
      path:'/devices/dev%2FA/update/check',body:{confirmed:true,fingerprint:'same'},
    })
  }
  assert.equal(updateRequest(available,updateRevision(available),null,now),undefined)
})

test('a stale install refusal leaves only a check until a new report, never approval for a new device or package', () => {
  const rejected = updateRevision(available)
  const failed = updateView(available, now, rejected)
  assert.equal(failed.action,'重新检查')
  assert.equal(failed.install,false)
  assert.equal(failed.notice,'failure')
  assert.equal(updateRequest(available,rejected,offer,now,rejected),undefined)
  assert.deepEqual(updateRequest(available,rejected,null,now,rejected), {
    path:'/devices/dev%2FA/update/check', body:{confirmed:true,fingerprint:'same'},
  })
  for (const change of [{id:'dev/B'},{fingerprint:'other'},{update:{...available.update,offer:'b'.repeat(64)}}]) {
    const latest = {...available,...change}
    assert.equal(updateRequest(latest,rejected,offer,now),undefined)
    assert.equal(updateRequest(latest,rejected,latest.update.offer,now),undefined)
    assert.equal(updateView(latest,now,rejected).action,'立即更新')
    assert.equal(updateRequest(latest,updateRevision(latest),null,now,rejected),undefined)
  }
})
