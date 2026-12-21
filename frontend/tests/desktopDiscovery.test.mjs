import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { matchDesktop } from '../src/teamops/desktopDiscovery.ts'

const hash = value => createHash('sha256').update(value).digest('hex')
const pc = { id: 'pc', state: 'ACTIVE', online: true, fingerprint: 'AABBCCDDEE33', grants: { meetings: true }, meetingSource: 'CLI' }

test('local proof is fresh and bound to an exact active or pending authorized record', async () => {
  const nonce = hash('probe')
  const paired = { state: 'paired', nonce, proof: hash(nonce + ':' + pc.id + ':' + pc.fingerprint) }
  assert.equal(await matchDesktop(paired, [{ ...pc, id: 'other' }, pc]), pc)
  assert.equal(await matchDesktop({ ...paired, nonce: hash('fresh') }, [pc]), undefined)
  for (const change of [{ id: 'other' }, { state: 'REVOKED' }, { fingerprint: 'invalid' }, { grants: null }, { meetingSource: 'EXPORT' }]) {
    assert.equal(await matchDesktop(paired, [{ ...pc, ...change }]), undefined)
  }
})

test('new pairing follows only the local offer and ignores concurrent devices', async () => {
  const challenge = hash('offer')
  const ready = { state: 'ready', challenge, proof: hash(challenge + ':device:' + pc.fingerprint) }
  const fresh = { ...pc, state: 'PENDING', online: false }
  const other = { ...fresh, fingerprint: 'BBAA00112233' }
  assert.equal(await matchDesktop(ready, [other, fresh]), fresh)
  assert.equal(await matchDesktop(ready, [other]), undefined)
})
