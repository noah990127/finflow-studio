export type Passage = { start: number; end: number; text: string }
export type DraftEdit = { original: string; selection: Passage; text: string }
export function selectPassage(body: string,start: number,end: number): Passage | undefined {
  if (!Number.isInteger(start) || !Number.isInteger(end) || start<0 || end<=start || end>body.length) return
  const text = body.slice(start,end)
  if (text.trim()) return {start,end,text}
}

// Rendered Markdown may hide delimiters or contain duplicate passages. Never
// guess which occurrence to overwrite. Source editor ranges are unambiguous.
export function renderedPassage(body: string,text: string) {
  const at=body.indexOf(text)
  if (at<0 || body.indexOf(text,at+1)>=0) return
  return selectPassage(body,at,at+text.length)
}

export function editedBody(current: string,edit: DraftEdit) {
  const { start,end,text }=edit.selection
  if (current!==edit.original || selectPassage(current,start,end)?.text!==text)
    throw new Error('草稿已变化，请重新选取要处理的文字。')
  const next=current.slice(0,start)+edit.text+current.slice(end)
  if (new Blob([next]).size>2*1024*1024) throw new Error('修改后超过 2 MiB，请精简内容。')
  return next
}

// A passage is never silently widened to the whole document if its position is stale.
export function reviewExcerpt(body:string, selected?:Passage):Passage | undefined {
  const passage=selected ? selectPassage(body,selected.start,selected.end) : selectPassage(body,0,body.length)
  if (!passage || passage.text.length>8000 || selected && selected.text!==passage.text) return
  if (/^[\uDC00-\uDFFF]|[\uD800-\uDBFF]$/u.test(passage.text)) return
  return passage
}

// Keep untrusted comments as inert text when explicitly adding them to a draft.
export function reviewNote(answer:string,version:number) {
  return '第 '+version+' 版评审意见\n\n'+answer.replace(/\r\n?/g,'\n').split('\n').map(line=>'    '+line).join('\n')
}
