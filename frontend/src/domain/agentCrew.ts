export type Role = { name: string; instructions: string; deliverable?: string; acceptance?: string; queryTools?: string[] }
export type Crew = { id: string; name: string; version: number; roles: Role[] }
export type MemberDraft = Role & { id?: string; version: number }

export const maxMembers = 50
export const maxSelected = 5

// A preset becomes an ordinary private member when the user adds it.
export const memberTemplates: Array<Role & { summary: string }> = [
  {
    name: '资料核对', summary: '核查数字和出处，标出矛盾与缺口',
    instructions: '核对用户给出的资料，按主题列出可核实的事实、数字、时间和出处。区分已完成、正在推进和计划中的事项，指出相互矛盾的内容和需要补充的证据。输出可直接使用的核对清单。',
  },
  {
    name: '周报助手', summary: '梳理成果、风险和下周计划',
    instructions: '以原始工作记录为准，参考已有核对意见，撰写一页周报。先说结论，再列本周成果、需要协调的问题和下周计划。保留原始数据和出处，不把计划当成果。文末单列仍需本人核实的内容。',
  },
  {
    name: '会议助手', summary: '整理纪要，提取责任人和期限',
    instructions: '核对会议原文和已有分析，区分决定、建议和未决问题，合并重复事项。输出简洁纪要和行动清单，注明交付要求、负责人、期限和依据。缺失处写待确认，不声称已发送或派单。',
  },
  {
    name: '方案评审', summary: '比较方案，给出风险和决策建议',
    instructions: '对照原始需求和已有建议，按统一标准比较可选方案。给出建议、取舍依据、关键风险和缓解措施。区分事实与假设，未知成本不做估算，列明仍需人判断的事项。',
  },
]

const canonical = (value: string) => value.trim().toLowerCase()

export function draftFor(member?: Crew): MemberDraft {
  return member ? {
    id: member.id, version: member.version, name: member.name, instructions: member.roles[0].instructions, ...deliveryFields(member.roles[0]),
  } : { name: '', version: 0, instructions: '' }
}

export const queryTools = { wetask: 'WeTask 工单', outlook: 'Outlook 邮件', notes: '已发布纪要', device: 'WeLink 本机纪要' }

export function allowsQuery(members: Crew[], id: string) {
  const tool = id.startsWith('device/') ? 'device' : id
  return members.every(member => member.roles.every(role => !role.queryTools || role.queryTools.includes(tool)))
}

function deliveryFields(role: Role) {
  const deliverable = role.deliverable?.trim()
  const acceptance = role.acceptance?.trim()
  return { ...(deliverable ? { deliverable } : {}), ...(acceptance ? { acceptance } : {}),
    ...(role.queryTools ? { queryTools: [...role.queryTools] } : {}) }
}

// Use the same name in both fields. No other member, task or conversation data is sent.
export function memberInput(draft: MemberDraft) {
  const name = draft.name.trim()
  return {
    ...(draft.id ? { id: draft.id } : {}),
    version: draft.version,
    name,
    roles: [{ name, instructions: draft.instructions.trim(), ...deliveryFields(draft) }],
  }
}

export function checkMember(draft: MemberDraft, existing: Crew[]) {
  const { id, name, roles: [role] } = memberInput(draft)
  if (!name || name.length > 32) return '请填写 1 至 32 字的成员名称。'
  if (existing.some(item => item.id !== id && canonical(item.name) === canonical(name)))
    return '已有同名成员，请换个名称。'
  if (!id && existing.length >= maxMembers) return '最多保存 ' + maxMembers + ' 位成员，请先删除不再使用的成员。'
  if (!role.instructions || role.instructions.length > 1200) return '请填写 1 至 1200 字的职责。'
  if ((role.deliverable?.length ?? 0) > 400 || (role.acceptance?.length ?? 0) > 600)
    return '预期交付最多 400 字，验收标准最多 600 字。'
  return ''
}

export function availableTemplates(saved: Crew[]) {
  const names = new Set(saved.map(item => canonical(item.name)))
  return memberTemplates.filter(item => !names.has(canonical(item.name)))
}

// Choosing again appends the member at the end. Editing keeps the execution order intact.
export function selectMember(selected: Crew[], member: Crew) {
  if (selected.some(item => item.id === member.id)) {
    return selected.map(item => item.id === member.id ? member : item)
  }
  return selected.length < maxSelected ? [...selected, member] : selected
}

// A concurrent edit may replace the instructions. Require the user to select that version again.
export function validSelection(selected: Crew[], saved: Crew[]) {
  return selected.filter(item => saved.some(current => current.id === item.id && current.version === item.version))
}

// Local advisory matching. A tie or a single generic word must never pick a person.
// No private member list, team text or question is sent to a routing model.
export function suggestMember(goal: string, catalog: Crew[]) {
  function terms(value: string) {
    const out = new Set<string>()
    for (const token of value.normalize('NFKC').toLowerCase().match(/[a-z][a-z0-9_-]+|[\p{Script=Han}]{2,}/gu) ?? []) {
      if (/^[a-z]/.test(token)) out.add(token)
      else for (let i = 1; i < token.length; i++) out.add(token.slice(i - 1, i + 1))
    }
    return out
  }
  const words = terms(goal)
  for (const word of ['整理','完成','需要','请帮','帮我','撰写','输出','生成','任务','项目','资料','要求','成员','工作','助手','一份','团队','核实','提供','根据','本次','内容']) words.delete(word)
  const overlap = (text: string) => Array.from(terms(text)).filter(t => words.has(t)).length
  const scores = catalog.filter(m => m.roles.length === 1).map(member => {
    const role = member.roles[0]
    const score = overlap(member.name) * 4 + overlap(role.deliverable ?? '') * 2 + overlap(role.instructions)
    return { member, score }
  }).sort((a,b) => b.score - a.score)
  const top = scores[0]
  return top && top.score >= 2 && top.score !== scores[1]?.score ? top.member : undefined
}
