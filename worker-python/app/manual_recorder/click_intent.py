"""Local, value-free evidence shared by demonstration and native replay."""

# Inspect the control, including clicks on a child SVG. Do not infer a write
# from position in the script, icons, CSS class names or arbitrary page text.
CLICK_INTENT = r"""el => {
    const editor = el.closest('[contenteditable]:not([contenteditable=false])')
    if (editor && editor === document.activeElement && el.isContentEditable &&
        !el.closest('a,button,input,select,textarea,[role=button],[role=link],[onclick],[contenteditable=false]')) {
        let n = el, depth = 0
        while (n && n !== editor && n.matches('div,p,span,b,i,strong,em,br') &&
               !n.hasAttribute('tabindex') && !n.hasAttribute('role')) {
            n = n.parentElement
            depth++
        }
        if (n === editor && depth < 6) return {editorDepth:depth}
    }
    if (el.isContentEditable || el.closest('textarea,input:not([type=submit],[type=button])')) return {}
    const button = el.closest('button,input[type=submit],input[type=button],[role=button]')
    for (let n=button || el, i=0; n && i<6; n=n.parentElement,i++) {
        const control = n.matches('button,input[type=submit],input[type=button],[role=button]')
        if (n.matches('form,body,html,textarea,select')) break
        const label = (n.getAttribute('aria-label') || n.getAttribute('title') ||
            (n.matches('input[type=submit],input[type=button]') ? n.value : '') ||
            (control || (i<3 && n.childElementCount<=2) ? n.innerText : '') || '').trim()
        const action = label.replace(/\s+/g,'').replace(/[（(](?:ctrl|cmd|⌘).*$/i,'')
        if (/^(发送|发送邮件|立即发送|确认发送|投递|send|sendmail|sendemail)$/i.test(action))
            return {submit:'send',action}
        if (/^(提交|确认提交|立即提交|提交表单|提交申请|提交订单|submit|submitform)$/i.test(action)
            || (control && /^(提交|submit).{1,16}$/i.test(action)))
            return {submit:'submit',action}
        if (control) return n.form && n.type==='submit' ? {submit:'form',action} : {}
        if (n.matches('a,input,select,form,body,[role=link]')) break
    }
    return {}
}"""
