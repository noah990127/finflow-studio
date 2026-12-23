import test from 'node:test'
import assert from 'node:assert/strict'
import {prepareWeTaskRequest, weTaskInstructions} from '../src/domain/weTaskPrompt.ts'

test('one editable request preserves meeting parameters and removes duplicate links',()=>{
  const a='https://meeting.example/session?team=A&week=1', b='https://meeting.example/#/session?week=2'
  const request=prepareWeTaskRequest(' '+a+'\n'+b+'\n'+a, ' 采购平台 ', '只处理张三的任务')
  assert.equal(request.text,'请根据以下会议管理 WeTask 项目「采购平台」的任务。\n'+a+'\n'+b+'\n\n只处理张三的任务')
})
test('template requires both inputs and rejects login credentials',()=>{
  const url='https://meeting.example/'
  for(const value of ['', '会议', 'javascript:alert(1)', url+'#room?token=abc', url+'?sessionId=private', 'https://user:pass@meeting.example/', url+'\nwrong']){
    assert.equal(prepareWeTaskRequest(value,'采购平台',weTaskInstructions).field,'links')
  }
  assert.equal(prepareWeTaskRequest(url,'  ',weTaskInstructions).field,'project')
})
test('default instructions ask for evidence, confirmation and explicit deletion approval',()=>{
  for(const term of ['别重复建任务','进度','描述','会议依据','没提到的保留','删除要单独确认','手动处理'])
    assert.ok(weTaskInstructions.includes(term))
})
