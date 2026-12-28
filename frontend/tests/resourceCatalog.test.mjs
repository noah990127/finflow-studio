import test from 'node:test'
import assert from 'node:assert/strict'
import {buildCatalog,readableName} from '../src/domain/resourceCatalog.ts'
const resource=(id,name)=>({id,name,projectId:'p',resourceType:'DATA_FILE',currentVersion:1,status:'READY',updatedAt:'2026-11-27T01:00:00Z'})
const work={sessionId:'w',title:'周会',stages:[]}
const state={definition:{implementation:{results:[{stepId:'table',title:'任务表',scope:'PER_RUN'},{stepId:'tree',title:'WBS',scope:'PER_RUN'}]}},runs:[{id:'r1',status:'SUCCEEDED',createdAt:'2026-11-26T01:00:00Z',stages:[{id:'table',output:{resourceId:'a'}},{id:'tree',output:{resourceId:'b'}}]},{id:'r2',status:'FAILED',createdAt:'2026-11-27T01:00:00Z',stages:[{id:'table',output:{resourceId:'c'}}]}]}
const rules=['table','tree'].map(stepId=>({sessionId:'w',stepId,groupKey:'tasks',title:'项目任务台账',category:'LEDGER',viewLabel:stepId,hidden:false}))
test('same names stay independent without declared identity',()=>{const c=buildCatalog([resource('1','任务.view.json'),resource('2','任务.view.json')],[],{}, {rules:[]},new Set());assert.equal(c.entries.length,2)})
test('explicit step identities group runs and views while retaining partial-run provenance',()=>{const c=buildCatalog([resource('a','表.view.json'),resource('b','树.view.json'),resource('c','表.view.json')],[work],{w:state},{rules},new Set());assert.equal(c.entries.length,1);assert.equal(c.entries[0].members.length,3);assert.equal(c.entries[0].members[0].runStatus,'FAILED');assert.equal(c.entries[0].title,'项目任务台账')})
test('rules hide internal files without removing source resources and do not merge other work',()=>{const resources=[resource('a','表.view.json'),resource('z','表.view.json')];const c=buildCatalog(resources,[work],{w:state},{rules:[{...rules[0],hidden:true}]},new Set());assert.equal(c.entries.length,1);assert.equal(c.entries[0].members[0].resource.id,'z');assert.equal(c.technical.length,1);assert.equal(resources.length,2)})
test('native object has one entry with linked historical views',()=>{const o={key:'tasks',title:'台账',rows:[],schema:{views:[]}};const c=buildCatalog([resource('a','表.view.json')],[work],{w:state},{rules:[{...rules[0],groupKey:'object:tasks'}]},new Set(),[o]);assert.equal(c.entries.length,1);assert.equal(c.entries[0].object,o);assert.equal(c.entries[0].members.length,1)})
test('display names remove known technical suffix only',()=>{assert.equal(readableName('人员负荷.view.json'),'人员负荷');assert.equal(readableName('客户.v2.方案'),'客户.v2.方案')})

test('complete provenance groups older runs even without execution-panel state',()=>{const outputs=[1,2].map(n=>({resourceId:String(n),sessionId:'w',stepId:'table',runId:'run'+n,runStatus:'SUCCEEDED',date:'2026-11-27T01:00:00Z',title:'任务表',category:'ANALYSIS',visible:true}));const c=buildCatalog([resource('1','表.view.json'),resource('2','表.view.json')],[work],{}, {rules},new Set(),[],[],outputs);assert.equal(c.entries.length,1);assert.equal(c.entries[0].members.length,2)})

test('unconfigured project uses only unfiled regardless of file format or output scope',()=>{
 const c=buildCatalog([resource('a','销售.view.json'),{...resource('b','合同.pdf'),resourceType:'DELIVERABLE'}],[],{}, {rules:[]},new Set(),[{key:'customers',title:'客户',rows:[],schema:{views:[]}}],[{key:'calls',title:'访谈',count:0}]);
 assert.deepEqual(new Set(c.entries.map(e=>e.category)),new Set(['UNFILED']));
})
test('project-specific categories and names apply to native entries without linked files',()=>{
 const rules=[{groupKey:'object:customers',title:'客户跟进',category:'sales',viewLabel:'记录',hidden:false},{groupKey:'collection:calls',title:'访谈记录',category:'research',viewLabel:'历史',hidden:false}];
 const c=buildCatalog([],[],{}, {rules},new Set(),[{key:'customers',title:'客户',rows:[],schema:{views:[]}}],[{key:'calls',title:'访谈',count:0}]);
 assert.deepEqual(c.entries.map(e=>[e.title,e.category]),[['客户跟进','sales'],['访谈记录','research']]);
})

test('a category contains separate files and removing it preserves their identities',()=>{
 const files=[resource('m1','周一.md'),resource('m2','周五.md')]
 const rules=files.map(f=>({resourceId:f.id,groupKey:'resource:'+f.id,title:f.name,category:'weekly',viewLabel:f.name,hidden:false}))
 const list=rules=>buildCatalog(files,[],{},{rules},new Set()).entries.map(e=>[e.category,e.members[0].resource.id])
 assert.deepEqual(list(rules),[['weekly','m1'],['weekly','m2']])
 assert.deepEqual(list(rules.map(r=>({...r,category:'UNFILED'}))),[['UNFILED','m1'],['UNFILED','m2']])
})

test('ledger file evidence stays with the ledger, retaining explicit categories and orphan archives',()=>{
 const object={id:'one',key:'ledger',title:'周会任务',rows:[],schema:{views:[]}}
 const history={key:'files_one',title:'原始记录',count:2}
 const list=(objects,rules=[])=>buildCatalog([resource('a','周一.md')],[],{},{rules},new Set(),objects,[history,{...history,key:'files_other'}]).entries.map(e=>e.key)
 assert.deepEqual(list([object]),['object:ledger','collection:files_other','resource:a'])
 assert.ok(list([]).includes('collection:files_one'))
 assert.ok(list([object],[{groupKey:'collection:files_one',category:'weekly',title:'手动归档'}]).includes('collection:files_one'))
})
