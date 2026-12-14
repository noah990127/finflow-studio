import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'

const frontend = fileURLToPath(new URL('../', import.meta.url))
const html = readFileSync(join(frontend, 'index.html'), 'utf8')
const manifest = JSON.parse(readFileSync(join(frontend, 'public/app.webmanifest'), 'utf8'))

test('desktop installation opens the deployment root, with no account, tenant or sharing state', () => {
  assert.match(html, /<link rel="manifest" href="\/app\.webmanifest"/)
  assert.equal(manifest.name, html.match(/<title>([^<]+)<\/title>/)[1])
  assert.equal(manifest.display, 'standalone')
  for (const property of ['scope', 'id', 'start_url']) assert.equal(manifest[property], '/')
  assert.deepEqual(manifest.shortcuts.map(({ name, url }) => [name, url]), [
    ['个人工作台', '/#/'], ['团队工作台', '/#/team'],
  ])
  assert.doesNotMatch(html + readFileSync(join(frontend, 'src/main.ts'), 'utf8'), /serviceWorker\.register|caches\.open/)
})

test('Chrome and Edge can resolve real 192px and 512px PNGs at the declared root paths', () => {
  for (const size of [192, 512]) {
    const icon = manifest.icons.find(item => item.sizes === size + 'x' + size)
    assert.equal(icon.type, 'image/png')
    assert.match(icon.src, /^\/[\w-]+\.png$/)
    const data = readFileSync(join(frontend, 'public', icon.src))
    assert.equal(data.subarray(0, 8).toString('hex'), '89504e470d0a1a0a')
    assert.equal(data.readUInt32BE(16), size)
    assert.equal(data.readUInt32BE(20), size)
  }
})
