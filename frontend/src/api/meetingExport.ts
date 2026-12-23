// Use the same loopback bridge and on-page assistant as other browser steps.
// The project server only receives the exported file, never the browser profile.
const origin = import.meta.env.VITE_MANUAL_RECORDER_ORIGIN || 'http://127.0.0.1:5186'
type Reply = {
  demo?: boolean; id?: string; pageAction?: string; pageDecision?: string
  preparationReady?: boolean; browserRunning?: boolean; status?: string
  warning?: string; name?: string; content?: string; error?: string
}

export async function transcript(project: string, url: string, demo: boolean, signal: AbortSignal,
                                 progress: (message: string) => void) {
  const nonce = crypto.randomUUID(), taskId = crypto.randomUUID()
  const frame = document.createElement('iframe')
  frame.hidden = true
  frame.title = '连接本机网页助手'
  let seq = 0
  function send(action: string, data: Record<string,unknown> = {}): Promise<Reply> {
    return new Promise((resolve, reject) => {
      if (signal.aborted) return reject(Error('已停止'))
      const current = ++seq
      function cleanup() {
        clearTimeout(timer)
        window.removeEventListener('message', receive)
        signal.removeEventListener('abort', abort)
      }
      function abort() { cleanup(); reject(Error('已停止')) }
      function receive(event: MessageEvent) {
        if (event.origin !== origin || event.source !== frame.contentWindow || event.data?.nonce !== nonce) return
        const msg = event.data
        if (action === 'connect' ? msg.type !== 'ready' : msg.type !== 'result' || msg.seq !== current) return
        cleanup()
        if (msg.error) reject(Error(msg.error))
        else resolve(msg.value)
      }
      const timer = setTimeout(() => {
        cleanup()
        reject(Error('网页助手未响应，请检查本机服务或手动上传原稿'))
      }, action === 'connect' ? 6000 : 90000)
      window.addEventListener('message', receive)
      signal.addEventListener('abort', abort, { once: true })
      if (action === 'connect') {
        frame.src = origin+'/guided?'+new URLSearchParams({parent: location.origin, nonce})
        document.body.appendChild(frame)
      } else frame.contentWindow?.postMessage({nonce, seq: current, action,
        data: {...data, taskId, failedDownload: 'defer'}}, origin)
    })
  }
  let live = false
  try {
    await send('connect')
    let result = await send('meeting', {project, url, demo})
    if (result.demo) {
      progress('首次使用请在打开的会议页登录，点「开始示范」，导出一份口水稿后在网页助手中完成示范。')
      await send('init', {sessionId:'meetings-'+project, stageId:'export', title:'导出会议口水稿', url})
      let state = await send('login')
      live = true
      const end = Date.now()+600000
      while (Date.now() < end) {
        if (state.pageAction === 'start' && state.preparationReady) {
          state = await send('record', {fields:{}, files:[]})
          progress('请导出一份口水稿，下载完成后在网页助手中确认结果。')
        } else if (['accept','reject'].includes(state.pageAction ?? '')) {
          state = await send('stop')
          live = false
          break
        } else if (state.status === 'ERROR' || state.browserRunning === false) {
          throw Error(state.error || '示范已关闭，请重新示范或补交原稿')
        } else {
          await new Promise(resolve => setTimeout(resolve, 850))
          state = await send('status')
        }
      }
      if (state.pageDecision !== 'accept') throw Error('示范未完成，请重新示范或补交原稿')
      result = await send('meeting', {project, url, record:state.id})
    }
    if (!result.content || !result.name) throw Error('未取得会议原稿，请检查网页助手版本')
    const bytes = Uint8Array.from(atob(result.content), c => c.charCodeAt(0))
    return {file:new File([bytes],result.name), warning:result.warning}
  } finally {
    if (live) await send('stop').catch(() => {})
    frame.remove()
  }
}
