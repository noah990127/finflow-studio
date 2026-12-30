import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import test from 'node:test'
import { matchesActor } from '../src/teamops/desktopDiscovery.ts'
import { emptyChoice, enrollment, sameOffer, transientFailure } from '../src/teamops/desktopPairing.ts'

const digest = value => createHash('sha256').update(value).digest('hex')
const now = Date.now()
const pending = {
  id: 'employee-pc', name: '手提电脑', fingerprint: 'AABBCCDDEE33', meetingSource: 'CLI',
  state: 'PENDING', online: false, expiresAt: new Date(now + 300000).toISOString(),
  grants: { meetings: false, browser: false, send: false, version: 1 },
}
const active = { ...pending, state: 'ACTIVE', online: true, grants: { ...pending.grants, meetings: true, version: 2 } }
const other = { ...active, id: 'office-pc', fingerprint: 'BBAA00112233' }
const challenge = digest('enrollment')
const offer = {
  state: 'ready', challenge, accountCheck: digest(challenge + ':user:employee'),
  proof: digest(challenge + ':device:' + pending.fingerprint),
}
function paired(round, device = pending) {
  const nonce = digest('discovery-' + round)
  return { state: 'paired', nonce, proof: digest(nonce + ':' + device.id + ':' + device.fingerprint) }
}

test('the selected employee and the complete initial offer must still match before pairing', async () => {
  assert.equal(await matchesActor(offer, 'employee'), true)
  assert.equal(await matchesActor(offer, 'another'), false)
  assert.equal(await matchesActor(offer, ''), false)
  assert.equal(sameOffer(offer, { ...offer }), true)
  for (const changed of [undefined, paired(1), { state: 'declined', proof: offer.proof },
    ...['proof', 'accountCheck', 'challenge'].map(field => ({ ...offer, [field]: digest('changed') }))]) {
    assert.equal(sameOffer(offer, changed), false)
  }
})

test('a fresh local confirmation permits one approval and only a matching live worker finishes it', async () => {
  const choice = { meetings: true, browser: false, send: true }
  const flow = enrollment(offer, choice, now)
  choice.browser = true
  assert.equal(flow.take(), undefined)
  assert.equal(await flow.inspect([other], offer, now), 'waiting')
  assert.equal(flow.device, undefined)
  assert.equal(await flow.inspect([other, pending], offer, now), 'confirm')
  assert.equal(flow.device.id, pending.id)
  assert.equal(await flow.inspect([pending], undefined, now), 'confirm')
  assert.equal(flow.take(), undefined)
  assert.equal(await flow.inspect([pending], paired(1), now), 'approve')
  assert.equal(flow.submitted, false)
  assert.deepEqual(flow.take(), { meetings: true, browser: false, send: false, version: 1 })
  assert.equal(flow.submitted, true)
  assert.equal(flow.take(), undefined)
  // A lost response must never result in a second POST.
  assert.equal(await flow.inspect([pending], paired(2), now), 'submitted')
  assert.equal(await flow.inspect([{ ...active, online: false }], paired(3), now), 'starting')
  assert.equal(await flow.inspect([active], undefined, now), 'starting')
  assert.equal(await flow.inspect([other, active], paired(4), now), 'online')
  assert.equal(flow.device.grants.version, active.grants.version)
  assert.equal(flow.take(), undefined)
})

test('resuming a pending desktop needs fresh evidence and a competing authorization is never replaced', async () => {
  const flow = enrollment(paired(0), emptyChoice(), now)
  assert.equal(await flow.inspect([pending], undefined, now), 'confirm')
  assert.equal(flow.take(), undefined)
  assert.equal(await flow.inspect([pending], paired(1), now), 'approve')
  assert.deepEqual(flow.take(), { meetings: false, browser: false, send: false, version: 1 })
  const anotherTab = enrollment(offer, { meetings: false, browser: true }, now)
  assert.equal(await anotherTab.inspect([pending], offer, now), 'confirm')
  assert.equal(await anotherTab.inspect([active], paired(2), now), 'online')
  assert.deepEqual(anotherTab.device.grants, active.grants)
  assert.equal(anotherTab.take(), undefined)
  assert.equal(await anotherTab.inspect([active], paired(3, other), now), 'changed')
  assert.equal(await anotherTab.inspect([pending], paired(4), now), 'changed')
})

test('loss of the initial device, employee proof, grant version or unique identity invalidates approval', async () => {
  const changedVersion = { ...pending, grants: { ...pending.grants, version: 2 } }
  const duplicate = { ...pending, id: 'another-id' }
  const oldReply = { ...paired(1), nonce: paired(2).nonce }
  for (const [items, local] of [
    [[], paired(2)], [[other], paired(2)], [[pending, duplicate], paired(2)], [[duplicate], paired(2, duplicate)],
    [[{ ...pending, state: 'REVOKED' }], paired(2)], [[{ ...pending, meetingSource: 'EXPORT' }], paired(2)],
    [[changedVersion], paired(2)], [[{ ...pending, grants: null }], paired(2)],
    [[pending], { ...offer, accountCheck: digest('another actor') }], [[pending], paired(2, other)], [[pending], oldReply],
  ]) {
    const flow = enrollment(offer, emptyChoice(), now)
    assert.equal(await flow.inspect([pending], paired(1), now), 'approve')
    assert.equal(await flow.inspect(items, local, now), 'changed')
    assert.equal(flow.take(), undefined)
  }
})

test('declining on Windows and either expiry deadline stop enrollment even with a valid desktop proof', async () => {
  const flow = enrollment(offer, emptyChoice(), now)
  assert.equal(await flow.inspect([], { state: 'declined', proof: offer.proof }, now), 'declined')
  assert.equal(flow.take(), undefined)
  for (const [expiresAt, time] of [
    [pending.expiresAt, now + 270000], [new Date(now).toISOString(), now], ['not a date', now],
  ]) {
    const expired = enrollment(offer, emptyChoice(), now)
    assert.equal(await expired.inspect([{ ...pending, expiresAt }], paired(1), time), 'expired')
    assert.equal(expired.take(), undefined)
  }
})

test('a cached local response, an unrelated decline or a device switch after submission stops this pairing', async () => {
  const resumed = enrollment(paired(1), emptyChoice(), now)
  assert.equal(await resumed.inspect([pending], paired(1), now), 'changed')
  assert.equal(resumed.take(), undefined)
  const different = enrollment(offer, emptyChoice(), now)
  assert.equal(await different.inspect([pending], { state: 'declined', proof: digest('other offer') }, now), 'changed')
  assert.equal(different.take(), undefined)
  const sent = enrollment(offer, emptyChoice(), now)
  assert.equal(await sent.inspect([pending], paired(1), now), 'approve')
  assert.ok(sent.take())
  assert.equal(await sent.inspect([pending], paired(2, other), now), 'changed')
  assert.equal(sent.take(), undefined)
})

test('a browser owner appearing during pairing blocks browser takeover even while offline', async () => {
  const owner = { ...other, online: false, grants: { ...other.grants, browser: true } }
  const choice = { meetings: true, browser: true }
  const flow = enrollment(offer, choice, now)
  assert.equal(await flow.inspect([pending], offer, now), 'confirm')
  assert.equal(await flow.inspect([pending, owner], paired(1), now), 'conflict')
  assert.equal(flow.take(), undefined)
  const meetings = enrollment(offer, { ...choice, browser: false }, now)
  assert.equal(await meetings.inspect([pending, owner], paired(2), now), 'approve')
  assert.equal(meetings.take().browser, false)
  const released = enrollment(offer, choice, now)
  assert.equal(await released.inspect([{ ...owner, state: 'REVOKED' }, pending], paired(3), now), 'approve')
  assert.equal(released.take().browser, true)
})

test('only network errors, timeouts, rate limits and server failures allow a read retry', () => {
  assert.equal(transientFailure(new TypeError('offline')), true)
  for (const status of [408, 429, 500, 502, 503]) assert.equal(transientFailure({ status }), true)
  for (const status of [400, 401, 403, 404, 409, 410, 422]) assert.equal(transientFailure({ status }), false)
})
