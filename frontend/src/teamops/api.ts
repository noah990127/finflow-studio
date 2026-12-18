import { request } from '../api/client'

function url(tenant: string, path: string) {
  return '/api/teamops' + (tenant ? '/' + encodeURIComponent(tenant) : '') + path
}

export function get<T>(tenant: string, path: string, params?: Record<string, string | number>) {
  const query = new URLSearchParams()
  for (const [key, value] of Object.entries(params ?? {})) {
    if (value !== undefined && value !== '') query.set(key, String(value))
  }
  return request<T>(url(tenant, path) + (query.size ? '?' + query : ''))
}

export function post<T>(tenant: string, path: string, body: object) {
  // Execution uses the fixed worker's streaming deadline. Ordinary writes keep the default.
  const timeout = path === '/brief' && 'useModel' in body && body.useModel ? 345_000
    : path.endsWith('/decision-brief') ? 65_000
    : path.startsWith('/execution/') && 'useModel' in body && body.useModel ? 345_000 : undefined
  return request<T>(url(tenant, path), { method: 'POST', body: JSON.stringify(body) }, timeout)
}

export function requestId() {
  if (crypto.randomUUID) return crypto.randomUUID()
  // Internal HTTP deployments may expose getRandomValues but not randomUUID.
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6] & 15) | 64
  bytes[8] = (bytes[8] & 63) | 128
  return Array.from(bytes, (b, i) => ([4, 6, 8, 10].includes(i) ? '-' : '') + b.toString(16).padStart(2, '0')).join('')
}

// Scope retries to this signed-in workspace. Keep the same key after an ambiguous
// timeout, but allow deliberate repeats once the server acknowledged a command.
const pending = new Map<string, string>()
export function clearWrites() { pending.clear() }
export async function write<T>(tenant: string, path: string, body: object) {
  const command = JSON.stringify([tenant, path, body])
  const key = pending.get(command) ?? requestId()
  pending.set(command, key)
  try {
    const result = await post<T>(tenant, path, { ...body, requestId: key })
    if (pending.get(command) === key) pending.delete(command)
    return result
  } catch (error) {
    const status = (error as {status?: number})?.status
    if (status && status < 500 && pending.get(command) === key) pending.delete(command)
    throw error
  }
}
