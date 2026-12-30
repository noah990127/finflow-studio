import { lexer, type Token } from 'marked'
import type { Turn } from './teamAgent'

export type TeamCopy = {
  actor:string; tenant:string; projectId?:string; kind:'REPORT_COPY'|'ANSWER_COPY'; reportScope?:string; compose:()=>string
}

// Plain task fields and model prose must stay inert in the editable Markdown.
// Escape GFM auto-links as well as explicit link/HTML syntax.
export function plainField(text:string) {
  return text.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;')
    .replace(/([\\`*_[\]~|#])/g,'\\$1')
    .replace(/:\/\//g,'&#58;//').replace(/www\./gi,m=>m.slice(0,-1)+'&#46;')
    .replace(/@/g,'&#64;').replace(/^(\s*)([-+]|\d+[.)])(?=\s|$)/gm,(_,space,marker)=>
      space+marker.slice(0,-1)+'\\'+marker.slice(-1))
}

export function editableAnswer(turn:Turn) {
  return (turn.type==='answer' || turn.type==='draft') && !!turn.text.trim()
    && !turn.external?.length && !turn.proposals?.length
}

// Keep the outline and tables. Never transfer a hidden model link destination,
// embedded media, diagram instructions, tool payload, user question or grant.
export function answerDraft(turn:Turn) {
  if (!editableAnswer(turn)) throw new Error('仅可编辑已完成的回答正文。')
  function markdown(tokens:Token[]=[]):string {
    return tokens.map(t=>{
      switch(t.type){
        case 'heading': return '#'.repeat(Math.min(t.depth+1,6))+' '+markdown(t.tokens)+'\n\n'
        case 'paragraph': return markdown(t.tokens)+'\n\n'
        case 'space': return '\n'
        case 'hr': return '\n---\n\n'
        case 'br': return '  \n'
        case 'blockquote': return markdown(t.tokens).trim().split('\n').map(line=>'> '+line).join('\n')+'\n\n'
        case 'list': return t.items.map((item:{tokens:Token[]},i:number)=>
          (t.ordered ? (Number(t.start)+i)+'. ' : '- ')+markdown(item.tokens).trim().replaceAll('\n','\n    ')).join('\n')+'\n\n'
        case 'table': {
          const line=(row:{tokens:Token[]}[])=>'| '+row.map(cell=>markdown(cell.tokens).replaceAll('\n',' ')).join(' | ')+' |'
          return '\n\n'+[line(t.header),'|'+ ' --- |'.repeat(t.header.length),...t.rows.map(line)].join('\n')+'\n\n'
        }
        case 'link': return markdown(t.tokens)
        case 'strong': return '**'+markdown(t.tokens)+'**'
        case 'em': return '*'+markdown(t.tokens)+'*'
        case 'del': return '~~'+markdown(t.tokens)+'~~'
        case 'code': {
          const fence='`'.repeat((t.text.match(/`+/g) || []).reduce((n:number,s:string)=>Math.max(n,s.length+1),3))
          return '\n'+fence+'text\n'+t.text+'\n'+fence+'\n\n'
        }
        default: return 'tokens' in t && t.tokens ? markdown(t.tokens) : plainField('text' in t ? t.text : t.raw)
      }
    }).join('')
  }
  return '# 工作助手草稿\n\n'+markdown(lexer(turn.text,{gfm:true,breaks:true})).trim()+'\n'
}
