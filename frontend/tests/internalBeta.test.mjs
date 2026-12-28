import test from 'node:test'
import assert from 'node:assert/strict'
import { workflowReadiness, executionStatus, executionProblem } from '../src/domain/executionExperience.ts'
import { pendingRequest, clearPendingRequest, saveDraft, readDraft } from '../src/domain/localDraft.ts'
import { uploadWithProgress } from '../src/api/upload.ts'
const store = new Map()
globalThis.sessionStorage = { getItem:k=>store.get(k), setItem:(k,v)=>store.set(k,v), removeItem:k=>store.delete(k) }
const resource = { id:'input', currentVersion:1 }
const definition = { id:'d1', version:1, verified:true, implementation:{steps:[]} }
const success = { id:'r', definitionId:'d1', status:'SUCCEEDED', snapshot:{source:{resourceId:'input',version:1}}, stages:[] }
test('validation applies only to the exact definition and unchanged inputs',()=>{
 assert.equal(workflowReadiness(null,[]).status,'DRAFT')
 assert.equal(workflowReadiness({definition:{...definition,verified:false},runs:[success]},[resource]).status,'UNVERIFIED')
 assert.equal(workflowReadiness({definition,runs:[success]},[resource]).status,'VERIFIED')
 assert.equal(workflowReadiness({definition,runs:[success]},[{...resource,currentVersion:2}]).status,'INPUT_CHANGED')
 assert.equal(workflowReadiness({definition,runs:[success]},[]).status,'INPUT_CHANGED')
 assert.equal(workflowReadiness({definition:{...definition,id:'d2'},runs:[success]},[resource]).status,'INPUT_CHANGED')
 assert.equal(workflowReadiness({definition,runs:[{...success,status:'FAILED'},success]},[resource]).status,'NEEDS_ATTENTION')
})
test('own versioned updates do not falsely invalidate a successful workflow',()=>{
 const run={...success,stages:[{output:{resourceId:'input',version:1}},{output:{resourceId:'input',version:2}}]}
 assert.equal(workflowReadiness({definition,runs:[run]},[{...resource,currentVersion:2}]).status,'VERIFIED')
})
test('failed execution is distinct from cancellation and ambiguous writes direct users to Agent',()=>{
 assert.notEqual(executionStatus('FAILED'),executionStatus('CANCELED'))
 assert.match(executionProblem('可能已经写入或提交').next,/避免重复提交.*右侧 Agent/)
 assert.match(executionProblem('输入资源不存在').next,/添加/)
 assert.match(executionProblem('服务重启中断').next,/先刷新/)
})
test('request identities survive page recreation and clear only after acknowledgement',()=>{
 const key='p:s';const first=pendingRequest(key,'definition1')
 assert.equal(pendingRequest(key,'definition1'),first)
 assert.notEqual(pendingRequest(key,'definition2'),first)
 clearPendingRequest(key);assert.notEqual(pendingRequest(key,'definition1'),first)
})
test('drafts are scoped per work, remain after failed submission, and tolerate unavailable storage',()=>{
 saveDraft('a','未完成要求');saveDraft('b','另一项工作')
 assert.equal(readDraft('a'),'未完成要求');assert.equal(readDraft('b'),'另一项工作')
 saveDraft('a','');assert.equal(readDraft('a'),'')
 const normal=globalThis.sessionStorage;globalThis.sessionStorage={getItem(){throw Error()},setItem(){throw Error()},removeItem(){throw Error()}}
 assert.equal(readDraft('a'),'');assert.doesNotThrow(()=>saveDraft('a','draft'));globalThis.sessionStorage=normal
})
test('100 percent transferred does not claim upload success before server saves resource',async()=>{
 let xhr;globalThis.XMLHttpRequest=class{constructor(){xhr=this;this.upload={}}open(){}send(){}}
 const progress=[];let finished=false
 const result=uploadWithProgress('/upload',new FormData(),p=>progress.push(p)).then(v=>{finished=true;return v})
 xhr.upload.onprogress({lengthComputable:true,loaded:100,total:100});await Promise.resolve()
 assert.deepEqual(progress,[100]);assert.equal(finished,false)
 xhr.status=200;xhr.responseText='{"id":"saved"}';xhr.onload();assert.equal((await result).id,'saved')
})
test('upload disconnect is not blindly retried and asks to reconcile saved files',async()=>{
 let xhr;let sends=0;globalThis.XMLHttpRequest=class{constructor(){xhr=this;this.upload={}}open(){}send(){sends++}}
 const pending=uploadWithProgress('/upload',new FormData());xhr.onerror()
 await assert.rejects(pending,/刷新资料列表/);assert.equal(sends,1)
})
