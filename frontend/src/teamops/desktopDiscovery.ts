import type { DesktopDevice } from './welink'

export type Ready = { state: 'ready'; challenge: string; accountCheck: string; proof: string }
export type Paired = { state: 'paired'; proof: string; nonce: string; accounts?: boolean }
export type LocalDesktop = Ready | Paired | { state: 'declined'; proof: string }

const endpoint = 'http://127.0.0.1:47831/v1/'
const hex = (bytes: Uint8Array) => Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('')
const digest = async (value: string) => hex(new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(value))))
const valid = (value: unknown): value is string => typeof value === 'string' && /^[0-9a-f]{64}$/.test(value)

export function supportedDesktop() {
  return window.top === window && location.protocol === 'https:' && /Windows NT/i.test(navigator.userAgent)
    && !/Windows Phone|Mobile/i.test(navigator.userAgent)
}

// Browsers expose different names as local network access evolves.
// Never treat an unsupported permission API as an installation result.
export async function detectionBlocked() {
  for (const name of ['loopback-network', 'local-network-access']) {
    try {
      const access = await navigator.permissions.query({ name: name as PermissionName })
      return access.state === 'denied'
    } catch { /* Try the older name or let fetch report availability. */ }
  }
  return false
}

async function local(action: 'discover' | 'connect' | 'account', nonce: string) {
  if (!valid(nonce)) throw new Error('助手响应无效')
  const result = await fetch(endpoint + action, {
    method: 'POST', body: JSON.stringify(nonce), headers: { 'Content-Type': 'application/json' },
    credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer', cache: 'no-store',
    signal: AbortSignal.timeout(action === 'connect' ? 5000 : 20000),
  })
  if (!result.ok) throw Object.assign(new Error('请重新检测本机助手。'), { status: result.status })
  return result
}

export async function probe(): Promise<LocalDesktop | undefined> {
  try {
    const nonce = hex(crypto.getRandomValues(new Uint8Array(32)))
    const result = await local('discover', nonce)
    const data = await result.json()
    if (!valid(data.proof)) return
    if (data.state === 'declined') return { state: 'declined', proof: data.proof }
    if (data.state === 'paired') return { state: 'paired', proof: data.proof, nonce, accounts: data.accounts === 'v1' }
    if (data.state === 'ready' && valid(data.challenge) && valid(data.accountCheck)) {
      return { state: 'ready', challenge: data.challenge, accountCheck: data.accountCheck, proof: data.proof }
    }
  } catch { /* Not running, local network denied, old version or unavailable. */ }
}

export async function matchesActor(offer: Ready, actor: string) {
  return !!actor && offer.accountCheck === await digest(offer.challenge + ':user:' + actor)
}

export async function connectLocal(offer: Ready) {
  await local('connect', offer.challenge)
}

// Match only against this account's server-authorized inventory. A single
// online device, a name, or a local response alone is not sufficient.
export async function matchDesktop(local: LocalDesktop, devices: DesktopDevice[]) {
  if (local.state === 'declined') return
  let match: DesktopDevice | undefined
  for (const device of devices) {
    if (device.state === 'REVOKED' || !device.grants || device.meetingSource !== 'CLI' || !device.fingerprint) continue
    const input = local.state === 'ready' ? local.challenge + ':device:' + device.fingerprint
      : local.nonce + ':' + device.id + ':' + device.fingerprint
    if (await digest(input) !== local.proof) continue
    if (match) return // An ambiguous local proof must never pick the first inventory row.
    match = device
  }
  return match
}

export const linkStates = ['READY', 'MISMATCH', 'LOGIN_REQUIRED', 'CLI_MISSING', 'UNAVAILABLE'] as const
export type LinkState = typeof linkStates[number] | 'LEGACY'
export async function checkWeLink(item: DesktopDevice): Promise<LinkState> {
  // Require fresh proof even after approval. The worker takes over discovery
  // from the first-run console and may have a different protocol version.
  if (!item.online || item.state !== 'ACTIVE') return 'UNAVAILABLE'
  const peer = await probe()
  if (peer?.state !== 'paired' || !await matchDesktop(peer, [item])) return 'UNAVAILABLE'
  if (!peer.accounts) return 'LEGACY'
  const key = await digest('welink:' + item.id + ':' + item.fingerprint)
  const data = await (await local('account', key)).json()
  return linkStates.find(value => value === data?.state) ?? 'UNAVAILABLE'
}
