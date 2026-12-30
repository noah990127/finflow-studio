import test from 'node:test'
import assert from 'node:assert/strict'
import { groupOf, morningRows, panelKey, draftKey } from '../src/teamops/morning.ts'
import { currentChoice } from '../src/teamops/dayFocus.ts'
import { closingSnapshot } from '../src/teamops/dayClosing.ts'

const now=Date.parse('2026-06-05T10:00:00Z')
const task={tenantId:'T',tenantName:'团队',id:'1',version:2,role:'OWNER',status:'IN_PROGRESS',
  title:'本周复核',progress:42,description:'机密附件'}
const support={...task,kind:'SUPPORT',reason:'NEEDS_HELP',owner:'张明',at:null}
const minutes={...task,kind:'MINUTES',owner:'',reason:'DRAFT',at:'2026-06-01T05:00:00Z',transcript:'私聊'}
const page={hasTeams:true,counts:{ALL:1},items:[task]}
const panel={actor:'me',items:[support,minutes]}
const job={id:'1',projectId:'p',projectName:'研发',sessionId:'s',title:'本周复核',status:'SUCCEEDED',body:'私人正文'}
const base={actor:'me',page,now,panel}

test('deduplicate by scoped identity, never by title or bare id; manager shortcuts never act as owner',()=>{
  const other={...support,tenantId:'T2'}
  const rows=morningRows({...base,panel:{...panel,items:[...panel.items,other]}})
  assert.equal(rows.length,3)
  assert.equal(rows[0].action,'帮忙协调')
  assert.ok(!rows.some(row=>row.shortcuts))
  assert.equal(currentChoice(rows,{key:panelKey(other),action:'assist',version:2}),undefined)
  assert.equal(currentChoice(rows,{key:panelKey(other),action:'open',version:1}),undefined)
  assert.ok(!rows.at(-1).due)
  assert.deepEqual(rows.map(groupOf),['work','work','review'])
  assert.doesNotMatch(JSON.stringify(rows),/机密|私聊/)
})
test('changed identities, expired invites and loss of membership drop supplemental rows',()=>{
  const expired={...job,state:'ACTIVE',version:2,expiresAt:new Date(now-1).toISOString()}
  const drafts={actor:'someone',rows:[job],active:[]}
  assert.deepEqual(morningRows({...base,actor:'',drafts}),[])
  assert.deepEqual(morningRows({...base,actor:'other',drafts,rooms:[expired],page:{hasTeams:true,items:[]}}),[])
  assert.deepEqual(morningRows({...base,page:{hasTeams:false,items:[]}}),[])
  assert.equal(morningRows({...base,page:{...page,items:[{...task,version:4}]}})[1].shortcuts,true)
})
test('running, successful, failed and resumed jobs show independent private routes and cannot overwrite a finished result',()=>{
  const drafts={actor:'me',rows:[job,{...job,id:'err',status:'FAILED'}],
    active:[{...job,status:'RUNNING'},{...job,projectId:'q',status:'RUNNING'},{...job,id:'x',status:'CANCELED'}]}
  const rows=morningRows({actor:'me',now,drafts})
  assert.deepEqual(rows.map(r=>r.action),['查看原因','打开初稿','查看进度'])
  assert.equal(rows[1].key,draftKey(job))
  assert.equal(groupOf(rows[2]),'active')
  assert.doesNotMatch(JSON.stringify(rows),/私人正文/)
})
test('fresh closeout labels drafts as tentative and strips unsupported fields, calendar content and links',()=>{
  const safe=closingSnapshot(page,undefined,now,'me',panel)
  assert.match(safe,/同事遇到阻塞/)
  assert.match(safe,/草稿待核对/)
  assert.doesNotMatch(safe,/机密|私聊|私人正文/)
  assert.doesNotMatch(closingSnapshot(page,undefined,now,'someone',panel),/纪要|同事遇到阻塞/)
})
test('coordination is ranked ahead of invitations and invitations do not authorize a task update',()=>{
  const room={...job,version:5,ownerName:'李华',state:'ACTIVE',expiresAt:new Date(now+360000).toISOString()}
  const rows=morningRows({...base,page:{...page,canvasReviews:2},rooms:[room]})
  assert.deepEqual(rows.map(r=>r.action),['帮忙协调','查看评审','核对纪要','进入协同'])
  assert.equal(currentChoice(rows,{key:'office:1',action:'progress',version:5}),undefined)
})
