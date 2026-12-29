// Same-tab, single-use handoff. Never put a prompt in a URL, web storage or a shared thread.
let pending: { actor: string; question: string; expires: number } | undefined

export function offerPersonalDraft(actor: string, question: string, workflow = false) {
  if (!actor || !question.trim() || question.length > (workflow ? 12000 : 2000)) return
  pending = { actor, question, expires: Date.now() + 30000 }
  location.hash = '/'
}

export function takePersonalDraft(actor: string) {
  const next = pending
  pending = undefined
  return next?.actor === actor && next.expires > Date.now() ? next.question : ''
}
