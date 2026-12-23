export const weTaskInstructions = [
  '请导出会议口水稿，按时间顺序对照 WeTask 现有任务，别重复建任务。',
  '新增会上安排的任务，更新进度、描述、负责人、截止日期和阻塞原因。明确取消的列为待删除，没提到的保留。',
  '变更清单注明前后差异和会议依据。有歧义先问我。等我确认后执行，删除要单独确认。区分已完成和需手动处理的事项。',
].join('\n')

export function prepareWeTaskRequest(links: string, project: string, instructions: string) {
  const urls = [...new Set(links.trim().split(/\s+/).filter(Boolean))]
  if (!urls.length) return { field: 'links', error: '请粘贴会议记录的分享链接。' }
  for (const [index, value] of urls.entries()) {
    let url: URL
    try { url = new URL(value) } catch { return { field: 'links', error: '第 '+(index+1)+' 个链接不完整，请检查。' } }
    if (!/^https?:\/\//i.test(value) || !url.hostname)
      return { field: 'links', error: '请使用以 https:// 或 http:// 开头的会议链接。' }
    const params = new URLSearchParams(url.hash.slice(1).replace(/^.*?\?/, ''))
    if (url.username || url.password || [...url.searchParams.keys(), ...params.keys()].some(
      key => /^(?:sid|session[_-]?id|(?:access[_-]|refresh[_-]|id[_-]|session[_-])?token|auth(?:orization)?|api[_-]?key|password|passwd|passcode|client[_-]secret)$/i.test(key)))
      return { field: 'links', error: '第 '+(index+1)+' 个链接含登录信息，请换成会议分享链接。' }
  }
  if (!project.trim()) return { field: 'project', error: '请填写 WeTask 中的项目名称。' }
  const text = ['请根据以下会议管理 WeTask 项目「'+project.trim()+'」的任务。', ...urls, '', instructions.trim()].join('\n')
  if (text.length > 60000) return { field: 'links', error: '内容太长，请分批添加会议或精简要求。' }
  return { text }
}
