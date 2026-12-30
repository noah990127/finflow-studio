import type { Project, WorkspaceResource } from '../api/client'

export const firstProjectName = '个人空间'

export const suggestions = [
  { label: '写周报', text: '请帮我写一份周报，按本周成果、风险和下周计划整理。先问我缺少的工作记录，不要虚构进度或数字。' },
  { label: '制定计划', text: '请先问清我的目标和截止时间，再拆成可执行的计划，标出先后顺序、验收标准和今天的第一步。先给我草稿，不分派任务。' },
  { label: '整理会议', text: '请根据我提供的会议记录起草纪要。先列最终决议和待拍板事项，再整理行动表、风险和分歧。每项注明发言或资料位置，核对数字、否定、撤回和改派。仅列原文明确的负责人、期限和验收条件，缺失项标为待确认。先给我草稿，不发送消息或派单。' },
] as const

export type PersonalStartRequest = { goal?: string; resource?: WorkspaceResource; files?: File[] }

export function fillGoal(current: string, suggestion: string) {
  if (!current.trim() || suggestions.some(item => item.text === current)) return suggestion
  if (current.includes(suggestion)) return current
  return current + '\n\n' + suggestion
}

// Only current-project uploads may display parse progress. They cannot start a draft until ready.
export function availableMaterials(projectId: string, resources: WorkspaceResource[], hidden: Set<string>, showParseStatus = false) {
  return resources.filter(item => projectId && item.projectId === projectId && !hidden.has(item.id)
    && ['KNOWLEDGE_FILE', 'OFFICE_FILE', 'DATA_FILE', 'DATASET', 'DELIVERABLE'].includes(item.resourceType)
    && (['READY', 'SUCCEEDED', 'COMPLETED'].includes(item.status)
      || (showParseStatus && item.resourceType.endsWith('_FILE') && ['PROCESSING', 'FAILED'].includes(item.status)))
    && Number.isSafeInteger(item.currentVersion) && item.currentVersion > 0)
}

export function tabular(resource: WorkspaceResource) {
  return ['DATA_FILE', 'DATASET'].includes(resource.resourceType) || /\.(xlsx?|xlsm|tsv|csv|parquet)$/i.test(resource.name)
}

export function materialPrompt(resource: WorkspaceResource, draft = '') {
  const version = '选中的资料 ' + JSON.stringify(resource.name) + ' 第 ' + resource.currentVersion + ' 版'
  if (draft.trim()) {
    if (draft.includes(version)) return draft
    return draft + '\n\n请参考' + version + '，版本不一致时请先告诉我。'
  }
  const goal = tabular(resource)
    ? '请核对数据口径，总结主要发现和异常，注明计算依据。'
    : '请整理一页摘要，列出结论、依据和待确认项，注明出处。'
  return '仅使用' + version + '。版本不一致时请先告诉我。' + goal + '只生成草稿，不对外发送。'
}

// Keep only a navigation hint in this tab. Project membership always comes from the server.
const key = (account: string) => 'finflow.personal.project.' + encodeURIComponent(account)

export function rememberProject(account: string, projectId: string) {
  if (!account || !projectId) return
  try { sessionStorage.setItem(key(account), projectId) } catch { /* Storage is optional. */ }
}

export function startingProject(account: string, projects: Project[]) {
  let previous = ''
  try { if (account) previous = sessionStorage.getItem(key(account)) ?? '' } catch { /* Use the default. */ }
  return projects.find(project => project.id === previous) ?? projects[0] ?? null
}
