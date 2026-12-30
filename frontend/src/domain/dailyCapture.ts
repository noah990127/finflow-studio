// The key is the original File object, never its user-controlled name.
// The draft store owns the lifetime of these objects. Closing the page,
// signing out or removing a clip never writes a snippet to browser storage.
const contents = new WeakMap<File, string>()
let sequence = 0

export function captureFile(text:string) {
  if (!text.trim()) throw new Error('请先输入或粘贴一条记录。')
  if (text.includes('\0')) throw new Error('这段记录包含无法读取的字符，请改用文件上传。')
  if (text.length > 250000) throw new Error('单条记录超过 25 万字，请保存为文件后添加。')
  // Do not expose the message in filenames, logs or uploaded project lists.
  const name='随手记-'+Date.now().toString(36)+'-'+(++sequence)+'.txt'
  const file=new File([text],name,{type:'text/plain;charset=utf-8'})
  contents.set(file,text)
  return file
}

export function captureText(file:File) { return contents.get(file) }

// Only a user-initiated drop or paste may supply input. Never ask the browser
// to read the clipboard. A rich paste can advertise both files and *hidden*
// source text. Use the file alone. Plain text in a text box remains a normal
// paste unless its maxlength would silently truncate it.
export function transferInput(data:Pick<DataTransfer,'files'|'getData'>|null, room?:number): {files?:File[];clip?:string}|undefined {
  if (!data) return
  const files=Array.from(data.files)
  if (files.length) return {files}
  const text=data.getData('text/plain')
  if (text.trim() && (room===undefined || text.length>room)) return {clip:text}
}

export function captureRoom(field?:HTMLTextAreaElement) {
  if (!field) return
  return field.maxLength-field.value.length+field.selectionEnd-field.selectionStart
}
