import type { DesktopDevice } from './welink'

type Ready = { state: 'ready'; challenge: string; accountCheck: string; proof: string }
type Paired = { state: 'paired'; proof: string; nonce: string }
export type LocalDesktop = Ready | Paired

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

async function local(action: 'discover' | 'connect', nonce: string) {
  if (!valid(nonce)) throw new Error('助手响应无效')
  const result = await fetch(endpoint + action, {
    method: 'POST', body: JSON.stringify(nonce), headers: { 'Content-Type': 'application/json' },
    credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer', cache: 'no-store',
    signal: AbortSignal.timeout(action === 'discover' ? 20000 : 5000),
  })
  if (!result.ok) throw new Error('请重新打开桌面助手，再检测一次。')
  return result
}

export async function probe(): Promise<LocalDesktop | undefined> {
  try {
    const nonce = hex(crypto.getRandomValues(new Uint8Array(32)))
    const result = await local('discover', nonce)
    const data = await result.json()
    if (!valid(data.proof)) return
    if (data.state === 'paired') return { state: 'paired', proof: data.proof, nonce }
    if (data.state === 'ready' && valid(data.challenge) && valid(data.accountCheck)) {
      return { state: 'ready', challenge: data.challenge, accountCheck: data.accountCheck, proof: data.proof }
    }
  } catch { /* Not running, local network denied, old version or unavailable. */ }
}

export async function connectLocal(offer: Ready) {
  await local('connect', offer.challenge)
}

// Match only against this account's server-authorized inventory. A single
// online device, a name, or a local response alone is not sufficient.
export async function matchDesktop(local: LocalDesktop, devices: DesktopDevice[]) {
  for (const device of devices) {
    if (device.state === 'REVOKED' || !device.grants || device.meetingSource !== 'CLI' || !device.fingerprint) continue
    const input = local.state === 'ready' ? local.challenge + ':device:' + device.fingerprint
      : local.nonce + ':' + device.id + ':' + device.fingerprint
    if (await digest(input) === local.proof) return device
  }
}
