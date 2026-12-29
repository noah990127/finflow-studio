import test from 'node:test'
import assert from 'node:assert/strict'
import { collaborationSource, existingRoom, inviteBody, roomWarning, saveFeedback } from '../src/domain/officeCollaboration.ts'

const input = { id: 'id', currentVersion: 4, resourceType: 'OFFICE_FILE', name: '预算.XLSX', mediaType: 'application/octet-stream' }

test('only unshared current DOCX, XLSX and PPTX originals can start a room', () => {
  assert.deepEqual(collaborationSource(input), { resourceId: 'id', kind: 'files', version: 4, title: '预算.XLSX' })
  assert.equal(collaborationSource(input, 4), undefined)
  assert.equal(collaborationSource(input, undefined, 'share'), undefined)
  for (const name of ['预算.xlsx.csv', '预算.xlsm', '预算.xls', '预算.pdf', '预算.doc', '预算.ppt']) {
    assert.equal(collaborationSource({ ...input, name }), undefined)
  }
  for (const resourceType of ['WEB_URL', 'DATASET', 'API_CONNECTION', 'DATABASE_CONNECTION']) {
    assert.equal(collaborationSource({ ...input, resourceType }), undefined)
  }
  const output = { ...input, resourceType: 'DELIVERABLE', name: '经营汇报 1.2', mediaType: 'pptx' }
  assert.deepEqual(collaborationSource(output), { resourceId: 'id', kind: 'deliverables', version: 4, title: '经营汇报 1.2.pptx' })
  assert.equal(collaborationSource({ ...output, name: '其他文件.docx' }), undefined)
  assert.equal(collaborationSource({ ...output, mediaType: 'docx' }).kind, 'deliverables')
})

test('only the current actor’s original room is resumed across saves', () => {
  const source = collaborationSource(input)
  const room = { ...source, id:'one', mine:true, version:7 }
  const alternatives = [{...room, mine:false}, {...room, kind:'deliverables'}, {...room, resourceId:'other'}]
  assert.equal(existingRoom(alternatives, source), undefined)
  assert.equal(existingRoom([...alternatives, room], source), room)
  assert.equal(existingRoom([room], undefined), undefined)
})

test('confirmation binds only the current version, project and unique selected usernames', () => {
  const source = collaborationSource(input)
  const members = [{ username:'alice', displayName:'林' }, { username:'chen', displayName:'林' }]
  const expected = { kind:'files', resourceId:'id', version:4, tenant:'t', project:'p', recipients:['alice', 'chen'], confirmed:true }
  assert.deepEqual(inviteBody(source, 't', 'p', members, true), expected)
  assert.equal(inviteBody(source, 't', 'p', members, false), undefined)
  assert.equal(inviteBody(source, 't', '', members, true), undefined)
  assert.equal(inviteBody(source, '', 'p', members, true), undefined)
  for (const list of [[], [{username:' '}], [...members, members[1]], Array.from({length:21}, (_,i) => ({username:String(i)}))])
    assert.equal(inviteBody(source, 't', 'p', list, true), undefined)
})

test('stop the current frame after final save, editing conflict or unknown state', () => {
  const editing = { state:'ACTIVE', version:8, generation:3 }
  assert.equal(roomWarning(editing, 3), '')
  assert.equal(roomWarning({...editing, version:9}, 3), '')
  assert.match(roomWarning(editing, 2), /重新进入/)
  assert.match(roomWarning({...editing, state:'CONFLICT'}, 3), /核对原件/)
  for (const state of ['ERROR','UNKNOWN']) assert.match(roomWarning({...editing, state}, 3), /停止编辑/)
})

test('a queued save only reports a receipt after fresh state from the server', () => {
  const request = { version:8, updatedAt:'t0', started:5000 }
  assert.equal(saveFeedback(request, request, 49999), '')
  assert.match(saveFeedback(request, request, 50000), /暂未收到/)
  assert.match(saveFeedback({...request, updatedAt:'t1'}, request, 6500), /版本未变/)
  assert.match(saveFeedback({...request, version:9}, request, 6500), /第 9 版/)
})
