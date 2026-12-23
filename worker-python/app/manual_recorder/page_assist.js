// Runs in a Chromium isolated world. No report text, cookies or file bytes here.
(() => {
  if (window !== top || location.origin !== __ALLOWED_ORIGIN__ || globalThis.__nexusUI) return
  const host = document.createElement('nexus-assist')
  host.style.cssText = 'all:initial!important;position:fixed!important;inset:0!important;pointer-events:none!important;z-index:2147483647!important'
  const shadow = host.attachShadow({mode:'closed'})
  const el = (tag, cls, text='') => {
    const node=document.createElement(tag)
    node.className=cls
    node.textContent=text
    return node
  }
  const sheet=new CSSStyleSheet()
  sheet.replaceSync(
    ':host{color-scheme:light} *{box-sizing:border-box;font:14px/1.55 system-ui,sans-serif;color:#203650}' +
    '.card,.picker,.orb{position:fixed;pointer-events:auto;background:white;border:1px solid #d4e2f1;box-shadow:0 6px 32px #14335d28;border-radius:16px;padding:14px;overflow:auto;max-height:85vh}' +
    '.card{bottom:18px;right:18px;width:min(320px,calc(100vw - 36px))}.orb{bottom:18px;right:18px;padding:10px 15px;border-radius:28px}' +
    '.picker{width:max-content;max-width:calc(100vw - 16px);padding:8px;border-radius:12px}.row{display:flex;align-items:center;gap:8px;flex-wrap:wrap}' +
    '.fields{display:flex;flex-wrap:wrap;gap:6px;margin:10px 0}.fields span{border-radius:6px;background:#f0f4fa;color:#51687f;padding:4px 7px;font-size:13px}.fields .ok{background:#e8f7f0;color:#136849}.fields .missing{background:#fff2e1;color:#924314}' +
    '.name{font-weight:650;flex:1}.bot{background:#2367d7;border-radius:9px;padding:6px;width:32px;height:32px;display:inline-flex;align-items:center}' +
    '.bot:before{content:"••";letter-spacing:3px;text-indent:3px;background:white;color:#235bba;width:20px;line-height:15px;border-radius:6px;text-align:center;font-weight:bold}' +
    'p{margin:8px 0;color:#47617c;white-space:pre-wrap;overflow-wrap:anywhere}button{border:0;cursor:pointer;border-radius:8px;padding:7px 12px;color:#1d59b4;background:#ecf4ff;font-weight:550}button:hover{filter:brightness(.95)}' +
    'button.primary{background:#2266ce;color:white}button.quiet{background:transparent;color:#51687f;padding:5px}.warn{color:#aa4819}.small{font-size:12px;margin:0 4px 6px}button:focus-visible{outline:2px solid #1563e7}')
  shadow.adoptedStyleSheets=[sheet]
  const labels={recipient:'收件人',subject:'主题',body:'正文'}
  const button=(text,action,cls='')=>{
    const b=el('button',cls,text)
    b.type='button'; b.dataset.cmd=action
    return b
  }
  const bot=()=>el('span','bot')
  let state={mode:'loading',keys:[]}, folded=false, picker, target, pending=false
  function send(action,extra={}){
    if(pending)return
    pending=true
    globalThis.__nexusDispatch(JSON.stringify({action,...extra}))
  }
  const downloadList=el('div','downloads')
  downloadList.setAttribute('role','status')
  function updateDownloads(files){
    state.downloads=files
    const saved=files.filter(f=>f.state==='saved').length
    const failed=files.some(f=>f.state==='failed')
    const badge=shadow.querySelector('.download-badge')
    if(badge)badge.textContent=failed?'文件保存失败':saved?'已保存到项目 '+saved+' 项':files.some(f=>f.state==='demo')?'已下载，待保存':files.length?'正在保存到项目':''
    downloadList.replaceChildren(...files.map(f=>{
      const label=f.state==='demo'?'已下载，结束示范并保存后归档':f.state==='saved'?'已保存到项目资料':f.state==='failed'?'保存失败，请在 Studio 点「重新保存文件」':'已下载，正在保存到项目'
      return el('p',f.state==='failed'?'warn':'',label+' · '+f.name)
    }))
  }
  function render(next){
    if(state.mode!==next.mode || next.error)folded=false
    state=next;pending=false
    shadow.replaceChildren(); picker=null
    if(folded){
      const orb=button(' '+(state.mode==='record'?'示范中':'Nexus'),'open','orb row')
      orb.prepend(bot());orb.append(el('span','download-badge'));shadow.append(orb);updateDownloads(state.downloads||[]);return
    }
    const panel=el('section','card'), title=el('div','row'), actions=el('div','row')
    panel.setAttribute('aria-label','Nexus 办理助手')
    title.append(bot(),el('span','name','Nexus · '+state.title),button('收起','fold','quiet'))
    panel.append(title,el('p',state.error?'warn':'',state.message))
    if(state.mode==='record' && state.keys.length){
      const list=el('div','fields')
      list.setAttribute('aria-label','本轮自动填写记录')
      for(const key of state.keys){
        const done=state.used.includes(key)
        list.append(el('span',done?'ok':'missing',labels[key]+(done?' 已记录':' 待记录')))
      }
      panel.append(list)
      const missing=state.keys.find(key=>!state.used.includes(key))
      if(!state.error && (missing || !state.filesPending)){
        const next=missing
          ? '提交前，请先点网页里的「'+labels[missing]+'」输入框。若弹出选项，选择「'+labels[missing]+'」。'
          : '请核对网页里的内容，确认无误后在网站上提交一次。看到结果后再结束示范。'
        panel.append(el('p','',next))
      }
    }
    for(const [action,text,primary] of state.buttons){
      const waiting=action==='finish' && (state.filesPending || state.keys.some(key=>!state.used.includes(key)))
      actions.append(button(text,action,waiting||action==='pause'?'quiet':primary?'primary':''))
    }
    panel.append(downloadList,actions);shadow.append(panel);updateDownloads(state.downloads||[])
  }
  const spec = node => {
    if(!node || node===host || !node.matches('textarea,input:not([type]),input:is([type=text],[type=email]),[contenteditable]:not([contenteditable=false])'))return
    const hint=[node.getAttribute('aria-label'),node.placeholder,node.name,node.id,...Array.from(node.labels||[],l=>l.innerText)].filter(Boolean).join(' ')
    if(node.disabled || node.readOnly || node.closest('[inert],[aria-hidden=true]') || /password|passwd|credential|passcode|one.time|otp|secret|验证码|密码|登录|username|cc[-_ ]number/i.test(hint+' '+node.autocomplete))return
    if(!node.getClientRects().length)return
    const candidates=[]
    for(const attr of ['aria-label','placeholder','name','data-testid','id']){
      const value=node.getAttribute(attr)
      if(value && value.length<=120 && !/[\r\n]/.test(value)){
        const selector=node.localName+'['+attr+'="'+CSS.escape(value)+'"]'
        if(document.querySelectorAll(selector).length===1)candidates.push(selector)
      }
    }
    const generic=node.isContentEditable?'[contenteditable]:not([contenteditable=false])':node.localName
    if(!candidates.length && document.querySelectorAll(generic).length===1)candidates.push(generic)
    const matches=state.keys.filter(key=>({
      recipient:/收件人|收件地址|\b(recipient|to)\b/i,
      subject:/邮件主题|主题|\bsubject\b/i,
      body:/邮件正文|正文|\b(message body|body)\b/i
    })[key]?.test(hint))
    return {selector:candidates[0], match:matches.length===1?matches[0]:null,
            empty:!(node.isContentEditable?node.innerText:node.value).trim()}
  }
  function hide(){picker?.remove();picker=null}
  function suggest(node,auto){
    hide()
    if(state.mode!=='record'||!state.keys.length||pending)return
    const info=spec(node)
    if(!info || document.activeElement!==node)return
    target=node
    if(!info.empty)return
    if(!info.selector){send('ambiguous');return}
    if(auto && info.match && !state.used.includes(info.match) && !state.error){
      send('fill',{key:info.match,selector:info.selector});return
    }
    picker=el('div','picker')
    picker.append(el('p','small','填入本轮内容'))
    const row=el('div','row')
    for(const key of state.keys)row.append(button(labels[key],'fill:'+key,info.match===key?'primary':''))
    row.append(button('自己填','hide','quiet'));picker.append(row);shadow.append(picker)
    const rect=node.getBoundingClientRect(), w=picker.offsetWidth,h=picker.offsetHeight
    picker.style.left=Math.max(8,Math.min(rect.left,innerWidth-w-8))+'px'
    picker.style.top=Math.max(8,Math.min(innerHeight-h-8,rect.bottom+h+8<innerHeight?rect.bottom+5:rect.top-h-5))+'px'
  }
  function command(action){
    if(action==='fold'||action==='open'){folded=action==='fold';render(state);return}
    if(action==='hide'){hide();return}
    if(action.startsWith('fill:')){
      const field=spec(target)
      if(field?.empty && field.selector && document.activeElement===target)
        send('fill',{key:action.slice(5),selector:field.selector})
      hide();return
    }
    send(action)
  }
  // Take assistant interactions out of the site's and Codegen's event streams.
  for(const type of ['pointerdown','pointerup','mousedown','mouseup','click','dblclick','keydown','keyup','contextmenu','mousemove']){
    window.addEventListener(type,e=>{
      if(e.target!==host)return
      e.stopImmediatePropagation()
      if(type==='mousedown'||type==='pointerdown')e.preventDefault()
      if(type!=='click'||!e.isTrusted)return
      const b=(e.detail===0?shadow.activeElement:shadow.elementFromPoint(e.clientX,e.clientY))?.closest('button')
      if(b?.dataset.cmd)command(b.dataset.cmd)
    },true)
  }
  window.addEventListener('click',e=>{
    if(e.isTrusted && e.target!==host && state.mode==='record'){
      const node=e.target.closest?.('[contenteditable]:not([contenteditable=false]),input,textarea')
      if(node)setTimeout(()=>suggest(node,true),110)
      else hide()
    }
  },true)
  window.addEventListener('input',hide,true)
  window.addEventListener('scroll',hide,true)
  window.addEventListener('keydown',e=>{if(e.key==='Escape')hide()},true)
  globalThis.__nexusUI={render, updateDownloads, shadow}
  const mount=()=>{document.documentElement.append(host);send('ready')}
  if(document.documentElement)mount()
  else document.addEventListener('DOMContentLoaded',mount,{once:true})
})()
