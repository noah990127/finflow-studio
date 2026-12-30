import test from 'node:test'
import assert from 'node:assert/strict'
import { marked } from 'marked'
import {contact,coordination,coordinationDraft} from '../src/teamops/deliveryRisks.ts'

const first={id:'a',version:5,owner:'staff',reviewer:'lead',title:'验收采购',dueAt:'2026-11-10T10:00:00Z',
  reason:'前置截止不早于后续截止',status:'IN_PROGRESS',firstId:'b',firstTitle:'内部月报',
  firstDue:'2026-11-09T10:00:00Z',waiting:3,activeOwner:true}
test('enter the right editor without granting a message or disclosing downstream work',()=>{
  const intent=coordination(first,'lead').intent
  assert.deepEqual(intent,{action:'REMIND',id:'a',version:5,dependency:true})
  assert.equal(coordination(first,'staff').intent,undefined)
  assert.equal(coordination({...first,status:'BLOCKED'},'lead').intent.action,'GUIDANCE')
  for(const change of [{activeOwner:false},{owner:''},{status:'CANCELLED'},{status:'REJECTED_CLAIM'},
    {status:'EXTENSION_REQUESTED'},{status:'SUBMITTED'}]){
    assert.equal(coordination({...first,...change},'lead').intent,undefined)
  }
  const reviewing={...first,status:'SUBMITTED'}
  assert.equal(contact(reviewing,id=>id),'验收人 lead')
  assert.equal(coordination(reviewing,'lead').label,'核对成果')
})
test('private brief attributes both ends to this tenant and never exports URL tokens or injected formatting',()=>{
  const bad={...first,title:'付款 <script>bad</script> ![img](https://x.test) \n# 假结论'}
  const raw=coordinationDraft({items:[bad,first],total:8},2,first.dueAt,id=>id,'team-x','https://studio.test/p?q=secret#private')
  assert.match(raw,/第 2 页，共 8 项/)
  assert.match(raw,/不.*同组可能影响同一任务/)
  assert.doesNotMatch(raw,/secret|private|影响 6 项/)
  const html=marked(raw)
  assert.doesNotMatch(html,/<script|<img|href="https:\/\/x\.test/)
  assert.equal((html.match(/href="https:\/\/studio.test\/p#\/team\?tenant=team-x(?:&amp;|&)task=[ab]"/g)||[]).length,4)
  assert.throws(()=>coordinationDraft({items:[],total:0},1,first.dueAt,id=>id,'tenant','https://studio.test'))
})
