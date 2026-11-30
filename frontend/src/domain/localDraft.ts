const prefix = 'finflow.draft.'
export function readDraft(key: string): string {
  try { const item = JSON.parse(sessionStorage.getItem(prefix + key) || 'null'); return item && Date.now() - item.at < 7 * 86400000 && typeof item.text === 'string' ? item.text : '' } catch { return '' }
}
export function saveDraft(key: string, text: string) {
  try { if (text) sessionStorage.setItem(prefix + key, JSON.stringify({ text, at: Date.now() })); else sessionStorage.removeItem(prefix + key) } catch { /* Storage restrictions must not prevent editing. */ }
}
export function pendingRequest(key: string, content: string): string {
  const slot = 'finflow.pending.' + key
  try { const previous = JSON.parse(sessionStorage.getItem(slot) || 'null'); if (previous?.content === content && typeof previous.id === 'string') return previous.id } catch { /* first attempt */ }
  const id = crypto.randomUUID()
  try { sessionStorage.setItem(slot, JSON.stringify({ id, content })) } catch { /* caller keeps its in-memory ID */ }
  return id
}
export function clearPendingRequest(key: string) { try { sessionStorage.removeItem('finflow.pending.' + key) } catch { /* optional persistence */ } }

export function storedRequest(key: string): string { try { return JSON.parse(sessionStorage.getItem('finflow.pending.' + key) || 'null')?.id || '' } catch { return '' } }
