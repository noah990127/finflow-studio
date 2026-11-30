import test from 'node:test'
import assert from 'node:assert/strict'
import { parsePresentation } from '../src/domain/presentation.ts'
import { cellColor } from '../src/domain/heatmap.ts'
test('matrix keeps missing distinct from measured zero',()=>{
 const p=parsePresentation(JSON.stringify({version:1,type:'heatmap',title:'分工',matrix:{rows:['甲','乙'],columns:['项目'],values:[[0],[null]]}}))
 assert.equal(p.matrix.values[0][0],0);assert.equal(p.matrix.values[1][0],null)
 assert.notEqual(cellColor(0,0,10),cellColor(null,0,10))
})
test('reject malformed dimensions duplicate labels and unsafe values',()=>{
 for(const matrix of [{rows:['甲','甲'],columns:['x'],values:[[1],[2]]},{rows:['甲'],columns:['x'],values:[[1,2]]},{rows:['甲'],columns:['x'],values:[['3']]}])assert.throws(()=>parsePresentation(JSON.stringify({version:1,type:'heatmap',title:'图',matrix})))
})
test('generic table uses declared field labels',()=>{
 const p=parsePresentation(JSON.stringify({version:1,type:'table',title:'台账',fields:[{key:'amount',label:'金额'}],rows:[{id:'1',amount:20}]}));assert.equal(p.fields[0].label,'金额')
 assert.throws(()=>parsePresentation(JSON.stringify({...p,rows:['invalid']})))
})
