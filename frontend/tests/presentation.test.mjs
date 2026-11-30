import test from 'node:test'
import assert from 'node:assert/strict'
import {parsePresentation,taskTree} from '../src/domain/presentation.ts'
const tasks=[{id:'a',title:'交付项目'},{id:'b',parentId:'a',title:'接口验证',owner:'小王',status:'进行中',progress:40}]
test('tasks validate and filtering preserves ancestors',()=>{const p=parsePresentation(JSON.stringify({version:1,type:'tasks',title:'计划',tasks}));assert.equal(taskTree(p.tasks,'小王')[0].children[0].id,'b')})
test('reject cycles duplicate ids missing parents and invalid progress',()=>{for(const data of [[{id:'a',title:'A',parentId:'a'}],[...tasks,tasks[0]],[{id:'c',title:'C',parentId:'missing'}],[{id:'a',title:'A',progress:101}]])assert.throws(()=>parsePresentation(JSON.stringify({version:1,type:'tasks',title:'计划',tasks:data})))})
test('chart schema rejects mismatched series and unknown versions',()=>{assert.throws(()=>parsePresentation(JSON.stringify({version:1,type:'chart',title:'图表',chart:{kind:'bar',labels:['A'],series:[{name:'x',values:[1,2]}]}})));assert.throws(()=>parsePresentation('{"version":2,"type":"tasks","title":"x","tasks":[]}'))})
