import test from 'node:test'
import assert from 'node:assert/strict'
import { mergeDocument, mergedDraft } from '../src/domain/documentMerge.ts'

const combined=(base,local,server,choices=[])=>mergedDraft(mergeDocument(base,local,server),choices)

test('keeps independent edits including adjacent rows, blank lines, added evidence and a missing final newline',()=>{
  const base='# 周报\n|研发|3|\n|测试|2|\n\n风险\n无'
  const mine=base.replace('研发|3','研发|5')+'\n新附件'
  const server=base.replace('测试|2','测试|4')
  assert.equal(combined(base,mine,server),mine.replace('测试|2','测试|4'))
  assert.equal(combined(base,server,mine),mine.replace('测试|2','测试|4'))
  assert.equal(combined(base,base,server),server)
  assert.equal(combined(base,mine,mine),mine)
})

test('two different edits to the same figure and removal of a modified note need separate decisions',()=>{
  const before='回款 30 万\n负责人\n项目一\n时间\n周三\n'
  const local='回款 60 万\n负责人\n时间\n周三\n验收人林一'
  const server='回款 90 万\n负责人\n项目二\n时间\n周三\n'
  const changes=mergeDocument(before,local,server)
  assert.equal(mergedDraft(changes,[]),undefined)
  assert.equal(mergedDraft(changes,['server']),undefined)
  assert.equal(mergedDraft(changes,['server','either']),undefined)
  assert.equal(mergedDraft(changes,['server','local']),'回款 90 万\n负责人\n时间\n周三\n验收人林一')
  assert.equal(mergedDraft(changes,['local','server']),'回款 60 万\n负责人\n项目二\n时间\n周三\n验收人林一')
})

test('no implicit overwrite for competing insertions, deletion of a complete document or an unavailable ancestor',()=>{
  assert.equal(combined('A\n','A\nX','A\nY'),undefined)
  assert.equal(combined('旧稿','','新稿'),undefined)
  assert.equal(combined('旧稿','','新稿',['local']),'')
  assert.equal(combined(undefined,'本地','服务端'),undefined)
  assert.equal(combined(undefined,'本地','服务端',['server']),'服务端')
})

test('moved, repeated and excessively fragmented sections degrade to manual review',()=>{
  assert.equal(combined('A\nB\nC\n','A\nC\nB\n','A\nB2\nC\n'),undefined)
  assert.equal(combined('A\nA\n','A\nX\n','Y\nA\n'),undefined)
  const large='a\n'.repeat(15001)
  assert.equal(combined(large,'x'+large,large+'y'),undefined)
  const rows=Array.from({length:101},(_,i)=>'a\n'+i+'\n').join('')
  const result=mergeDocument(rows,rows.replaceAll('a','b'),rows.replaceAll('a','c'))
  assert.equal(result.length,1)
  assert.equal(mergedDraft(result,[]),undefined)
})

test('distinct non-overlapping row updates preserve all rows and exact CRLF endings',()=>{
  const rows=Array.from({length:15},(_,i)=>'行 '+i+' 🧭\r\n')
  const base=rows.join('')
  for(const [i,a] of rows.entries()) for(const [j,b] of rows.entries()){
    const my=base.replace(a,'甲\r\n'), other=base.replace(b,'乙\r\n')
    assert.equal(combined(base,my,other),i===j?undefined:my.replace(b,'乙\r\n'))
  }
})
