// No storage or network access. The decryption key is non-exportable and tied to the open dialog.
export interface ProtectedSnippet {
  wrappedKey: string
  iv: string
  ciphertext: string
}

function bytes(data: string) {
  return Uint8Array.from(atob(data), char => char.charCodeAt(0))
}

export async function receiveKey() {
  const pair = await crypto.subtle.generateKey(
    { name: 'RSA-OAEP', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' },
    false, ['unwrapKey'],
  )
  const spki = await crypto.subtle.exportKey('spki', pair.publicKey)
  return { privateKey: pair.privateKey, publicKey: btoa(String.fromCharCode(...new Uint8Array(spki))) }
}

export async function openSnippet(id: string, key: CryptoKey, envelope: ProtectedSnippet) {
  const wrapped = bytes(envelope.wrappedKey)
  const iv = bytes(envelope.iv)
  const ciphertext = bytes(envelope.ciphertext)
  if (wrapped.length !== 256 || iv.length !== 12 || ciphertext.length < 17 || ciphertext.length > 8208) {
    throw new Error('消息格式无效')
  }
  const aes = await crypto.subtle.unwrapKey('raw', wrapped, key, 'RSA-OAEP',
    { name: 'AES-GCM', length: 256 }, false, ['decrypt'])
  const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv, additionalData: new TextEncoder().encode(id) }, aes, ciphertext)
  return new TextDecoder('utf-8', { fatal: true }).decode(plain)
}

// Deliberately conservative. A user must still check names, facts and sharing rights.
export function cleanSnippet(text: string) {
  return text.normalize('NFKC')
    .replace(/[\u0000-\u0008\u000b-\u001f\u007f\u200b-\u200f\u202a-\u202e\u2066-\u2069\ufeff]/gu, '')
    .replace(/(?:https?|ftp):\/\/[^\s，。；、]+/giu, '[链接已隐藏]')
    .replace(/(?:\b(?:bearer|password|password_hash|api[-_ ]?key|token|secret|authorization|access[-_]?token)\b|验证码|密码|密钥|令牌|口令)\s*(?:为|是|[:=])?\s*(?:bearer\s+)?[^\s,;，。；]+/giu, '[凭据已隐藏]')
    .replace(/(?:gh[pousr]_|github_pat_|sk-)[a-z0-9_-]{10,}/gi, '[凭据已隐藏]')
    .replace(/[a-z0-9_.%+-]+@[a-z0-9.-]+\.[a-z]{2,}/gi, '[邮箱已隐藏]')
    .replace(/(?<!\d)(?:\+?86[- ]?)?1[3-9]\d[- ]?\d{4}[- ]?\d{4}(?!\d)/g, '[电话已隐藏]')
    .replace(/(?<!\d)\d{15,19}[Xx]?(?!\d)/g, '[号码已隐藏]')
    .trim()
}
