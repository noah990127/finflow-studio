/** Upload progress describes bytes sent; completion waits for the saved resource response. */
export function uploadWithProgress<T>(url: string, body: FormData, progress?: (percent: number) => void): Promise<T> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('POST', url); xhr.withCredentials = true; xhr.timeout = 300000
    xhr.upload.onprogress = event => { if (event.lengthComputable) progress?.(Math.min(100, Math.round(event.loaded / event.total * 100))) }
    xhr.onload = () => {
      let result: any
      try { result = JSON.parse(xhr.responseText) } catch { reject(new Error('上传响应无法读取，请先刷新资料列表确认是否已保存，不要重复上传。')); return }
      if (xhr.status >= 200 && xhr.status < 300) { resolve(result as T); return }
      if (xhr.status === 401) window.dispatchEvent(new Event('finflow:unauthorized'))
      reject(new Error(result.message || result.detail || (xhr.status === 413 ? '文件超过服务支持的大小，请拆分后上传。' : '上传未完成，请检查资料列表后重试。')))
    }
    xhr.onerror = () => reject(new Error('上传连接中断，请先刷新资料列表确认结果；已上传的文件会保留。'))
    xhr.ontimeout = () => reject(new Error('上传或解析等待超时，请先刷新资料列表确认是否已保存。'))
    xhr.onabort = () => reject(new Error('上传已停止，请刷新资料列表确认已保存内容。'))
    xhr.send(body)
  })
}
