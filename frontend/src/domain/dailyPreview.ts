import DOMPurify from 'dompurify'
import { marked } from 'marked'
import type { WorkSource } from './agentCrewRun'
import { evidenceParts } from './dailyWork.ts'

// Use a narrower policy than the document editor. No model-provided links,
// images, styles, identifiers, UI controls or hidden sections in this preview.
// Download links are built exclusively from server-returned versioned sources.
export function dailyPreview(markdown:string, refs:Pick<WorkSource,'id'|'version'>[]) {
  const fragment=DOMPurify.sanitize(marked.parse(markdown,{async:false,gfm:true,breaks:true}),{
    RETURN_DOM_FRAGMENT:true,
    ALLOWED_TAGS:['p','br','hr','h1','h2','h3','h4','h5','h6','strong','em','del','blockquote','ul','ol','li','pre','code','table','thead','tbody','tr','th','td'],
    ALLOWED_ATTR:[],ALLOW_ARIA_ATTR:false,ALLOW_DATA_ATTR:false,
  })
  const result=document.createElement('article')
  result.append(fragment)
  if (!result.textContent?.trim()) result.textContent=markdown
  if (!refs.length) return result.innerHTML
  const walker=document.createTreeWalker(result,NodeFilter.SHOW_TEXT)
  const nodes:Text[]=[]
  while(walker.nextNode()) nodes.push(walker.currentNode as Text)
  for(const node of nodes){
    if(!node.data.includes('资料')) continue
    const content=document.createDocumentFragment()
    for(const piece of evidenceParts(node.data,refs)){
      if(!piece.url) content.append(piece.part)
      else{
        const link=document.createElement('a')
        link.textContent=piece.part
        link.href=piece.url
        link.download=''
        link.title='下载引用版本的原始资料'
        content.append(link)
      }
    }
    node.replaceWith(content)
  }
  return result.innerHTML
}
