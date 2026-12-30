import { matchDesktop, type LocalDesktop, type Ready, type Paired } from './desktopDiscovery.ts'
import type { DesktopDevice, DesktopGrants } from './welink'

export type Choice = Pick<DesktopGrants, 'meetings' | 'browser'>
export const emptyChoice = (): Choice => ({ meetings: false, browser: false })

export function sameOffer(a: Ready, b?: LocalDesktop) {
  return b?.state === 'ready' && a.proof === b.proof && a.challenge === b.challenge && a.accountCheck === b.accountCheck
}

// One short-lived, in-memory consent per user gesture. No persistent authorizations,
// codes or fingerprints are read from the browser in order to approve a device.
export function enrollment(offer: Ready | Paired, selected: Choice, now = Date.now()) {
  const grants = { meetings: selected.meetings === true, browser: selected.browser === true, send: false }
  const end = now + 270000
  let bound: DesktopDevice | undefined
  let sent = false
  let verified = false
  return {
    get device() { return bound },
    get submitted() { return sent },
    async inspect(items: DesktopDevice[], current?: LocalDesktop, time = Date.now()) {
      verified = false
      if (time >= end) return 'expired'
      if (current?.state === 'declined') return current.proof === offer.proof ? 'declined' : 'changed'
      if (offer.state === 'paired' && current?.state === 'paired' && current.nonce === offer.nonce) return 'changed'
      if (current?.state === 'ready' && (offer.state !== 'ready' || !sameOffer(offer, current))) return 'changed'
      const item = await matchDesktop(offer, items)
      if (!item) return bound ? 'changed' : 'waiting'
      if (!item.id || !item.grants || !Number.isSafeInteger(item.grants.version)) return 'changed'
      if (bound && (item.id !== bound.id || item.fingerprint !== bound.fingerprint)) return 'changed'
      if (item.state === 'ACTIVE') {
        // Another tab may have completed the same pairing. Never replace its grants.
        if (current?.state === 'paired' && !await matchDesktop(current, [item])) return 'changed'
        bound = item
        return item.online && current?.state === 'paired' ? 'online' : 'starting'
      }
      if (item.state !== 'PENDING' || !Number.isFinite(Date.parse(item.expiresAt)) || Date.parse(item.expiresAt) <= time) return 'expired'
      if (bound && (bound.state !== 'PENDING' || bound.grants?.version !== item.grants.version)) return 'changed'
      bound = item
      if (current?.state === 'paired' && !await matchDesktop(current, [item])) return 'changed'
      if (sent) return 'submitted'
      if (current?.state !== 'paired') return 'confirm'
      if (grants.browser && items.some(d => d.id !== item.id && d.state === 'ACTIVE' && d.grants?.browser)) return 'conflict'
      verified = true
      return 'approve'
    },
    // Calling code must have a fresh "approve" decision, including the local
    // Windows confirmation. Consume it before starting the asynchronous POST.
    take() {
      if (!verified || !bound?.grants || bound.state !== 'PENDING' || sent) return
      sent = true
      return { ...grants, version: bound.grants.version }
    },
  }
}

export function transientFailure(cause: unknown) {
  const status = (cause as { status?: number })?.status
  return !status || status >= 500 || status === 408 || status === 429
}
