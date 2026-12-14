import { test } from 'node:test'
import assert from 'node:assert/strict'
import { cleanSnippet, receiveKey, openSnippet } from '../src/teamops/chatPrivacy.ts'

test('local extraction hides routine private data while retaining reported progress', () => {
  const input = '完成 65% 验证。邮件 a@example.org 手机 13512345678 令牌：private1\nhttps://example.org/a?q=secret'
  const clean = cleanSnippet(input)
  assert.match(clean, /65%/)
  for (const marker of ['a@', 'example.org', '13512345678', 'private1', 'secret']) {
    assert.ok(!clean.includes(marker), marker)
  }
  assert.equal(clean, cleanSnippet(clean))
  assert.ok(!cleanSnippet('Authorization: Bearer auth-value').includes('auth-value'))
})

test('ephemeral WebCrypto handoff rejects wrong identity, another window and ciphertext tampering', async () => {
  const { publicKey, privateKey } = await receiveKey()
  assert.equal(privateKey.extractable, false)
  const rsa = await crypto.subtle.importKey('spki', Buffer.from(publicKey, 'base64'),
    { name: 'RSA-OAEP', hash: 'SHA-256' }, false, ['wrapKey'])
  const aes = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, true, ['encrypt'])
  const iv = crypto.getRandomValues(new Uint8Array(12))
  const id = crypto.randomUUID()
  const base64 = data => Buffer.from(data).toString('base64')
  const envelope = {
    wrappedKey: base64(await crypto.subtle.wrapKey('raw', aes, rsa, 'RSA-OAEP')),
    iv: base64(iv),
    ciphertext: base64(await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: Buffer.from(id) },
      aes, Buffer.from('完成 65%'))),
  }
  assert.equal(await openSnippet(id, privateKey, envelope), '完成 65%')
  await assert.rejects(openSnippet(crypto.randomUUID(), privateKey, envelope))
  await assert.rejects(openSnippet(id, (await receiveKey()).privateKey, envelope))
  const corrupted = Buffer.from(envelope.ciphertext, 'base64')
  corrupted[0] ^= 1
  await assert.rejects(openSnippet(id, privateKey, { ...envelope, ciphertext: base64(corrupted) }))
})
