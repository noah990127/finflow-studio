import type { ConnectionOption } from '../teamops/teamAgent'

// Assignments never expose proposal actions or implicit access to other capabilities
// (e.g. sending a message) offered by the same device.
export function crewReadable(option: ConnectionOption) {
  const source = option.id === 'wetask' ? 'ISSUES' : option.id === 'outlook' ? 'MAIL'
    : option.id === 'notes' ? 'MINUTES' : option.id.startsWith('device/') ? 'DESKTOP_NOTES' : ''
  return !!source && option.sources.includes(source)
}

export function proposedSources(goal: string, options: ConnectionOption[]) {
  // A suggestion is never an authorization. With a negative qualification
  // leave every box blank for the employee to choose.
  if (/不要|禁止|不使用|不查|不需要|排除|除外|不用|别查|勿|\b(?:no|not|never|exclude|without)\b/i.test(goal)) return []
  return options.filter(crewReadable).filter(option => {
    if (option.id === 'wetask') return /wetask|工单/i.test(goal)
    if (option.id === 'outlook') return /outlook|邮[件箱]|\be-?mail\b/i.test(goal)
    return /纪要|会议记录|会[议后]摘要|meeting minutes/i.test(goal)
  }).map(option => option.id)
}

export function proposedTopic(goal: string) {
  const match = goal.match(/《([^》]{2,64})》|\b([A-Z]{2,12}-[0-9]{1,12})\b|(?:本周|上周|本月|上月|最近)([\p{L}\p{N}]{2,20}?)(?:开发团队|团队|项目)/u)
  return match?.slice(1).find(Boolean)?.trim() ?? ''
}
