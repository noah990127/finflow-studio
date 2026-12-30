// Three snapshots, no text sent to a model. Only unchanged, unique lines can
// separate edits. If we cannot align a region, the author must decide.
export type Difference = { index: number; before?: string; local: string; server: string }
export type Change = string | Difference
export type Choice = 'local' | 'server'
const maxLines = 15000
const maxConflicts = 100

function lines(text:string) {
  // Keep line endings and a missing trailing newline byte-for-byte.
  const parts:string[] = []
  let from=0
  while (from<text.length) {
    if (parts.length===maxLines) return
    const end=text.indexOf('\n',from)
    const next=end<0?text.length:end+1
    parts.push(text.slice(from,next))
    from=next
  }
  return parts
}

function unique(parts:string[]) {
  const positions=new Map<string,number>()
  parts.forEach((part,i)=>positions.set(part,positions.has(part)?-1:i))
  return positions
}

export function mergeDocument(before:string|undefined, local:string, server:string):Change[] {
  if (local===server || before===local) return [server]
  if (before===server) return [local]
  const manual=[{index:0,before,local,server}]
  if (before===undefined) return manual
  const old=lines(before), left=lines(local), right=lines(server)
  if (!old || !left || !right) return manual
  const base=unique(old), mine=unique(left), theirs=unique(right)
  for (const side of [mine,theirs]) {
    let seen=-1
    for (const [line,at] of base) {
      const pos=side.get(line)
      if (at<0 || pos===undefined || pos<0) continue
      if (pos<seen) return manual
      seen=pos
    }
  }
  const plan:Change[]=[]
  let a=0,b=0,c=0,count=0
  function region(i:number,j:number,k:number) {
    const before=old!.slice(a,i).join(''), local=left!.slice(b,j).join(''), server=right!.slice(c,k).join('')
    if (local===server || before===local) plan.push(server)
    else if (before===server) plan.push(local)
    else if (i-a>1 && i-a===j-b && i-a===k-c &&
        old!.slice(a,i).every((line,n)=>base.get(line)!==-1 &&
          (line===left![b+n] || (mine.get(line)===undefined && !base.has(left![b+n]))) &&
          (line===right![c+n] || (theirs.get(line)===undefined && !base.has(right![c+n]))))) {
      // Adjacent edits on different, unambiguous lines need no manual choice.
      while (a<i && count<=maxConflicts) region(a+1,b+1,c+1)
    } else plan.push({index:count++,before,local,server})
    a=i;b=j;c=k
  }
  // Use unchanged anchors to isolate insertions and deletions. If a paragraph
  // moved, automatically combining two edits might duplicate or drop a block.
  for (let i=0;i<old.length;i++) {
    const line=old[i], j=mine.get(line)??-1,k=theirs.get(line)??-1
    if (base.get(line)!==i || j<0 || k<0) continue
    if (j<b || k<c) return manual
    region(i,j,k)
    plan.push(line)
    a++;b++;c++
    if (count>maxConflicts) return manual
  }
  region(old.length,left.length,right.length)
  return count>maxConflicts?manual:plan
}

export function mergedDraft(plan:Change[], choices:ReadonlyArray<Choice|undefined>) {
  const text:string[]=[]
  for (const item of plan) {
    if (typeof item==='string') text.push(item)
    else {
      const choice=choices[item.index]
      if (choice!=='local' && choice!=='server') return
      text.push(item[choice])
    }
  }
  return text.join('')
}
