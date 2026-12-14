import type { Directory, Group, Member, Unit } from './types'

/** Keep full paths for same-named teams. A shared subtree is visited only once per member. */
export function indexUnits(units: Unit[], members: Member[]) {
  const byId = new Map(units.map(unit => [unit.id, unit]))
  const children = new Map<string, Unit[]>()
  for (const unit of units) {
    const parent = byId.has(unit.parentId) ? unit.parentId : ''
    if (!children.has(parent)) children.set(parent, [])
    children.get(parent)!.push(unit)
  }
  const rows: Array<Unit & { path: string, ancestors: string[], branch: boolean }> = []
  function visit(parent: string, ancestors: string[], prefix: string) {
    for (const unit of children.get(parent) || []) {
      const path = prefix + unit.name
      rows.push({ ...unit, path, ancestors, branch: children.has(unit.id) })
      visit(unit.id, [...ancestors, unit.id], path + ' / ')
    }
  }
  visit('', [], '')
  const labels = new Map(rows.map(row => [row.id, row.path]))
  const roster = new Map<string, Set<string>>()
  const all = new Set<string>()
  for (const member of members) {
    all.add(member.username)
    for (let id of [member.unitId, ...member.teamIds]) {
      while (id && byId.has(id)) {
        if (!roster.has(id)) roster.set(id, new Set())
        if (roster.get(id)!.has(member.username)) break
        roster.get(id)!.add(member.username)
        id = byId.get(id)!.parentId
      }
    }
  }
  roster.set('', all)
  return { rows, labels, roster }
}

export function splitSkills(value: string) {
  return [...new Set(value.split(/[;,，；、\n]/).map(s => s.trim()).filter(Boolean))]
}

export function memberOptions(members: Member[]) {
  return members.map(m => ({
    label: m.displayName !== m.username ? m.displayName + ' · ' + m.username : m.username,
    value: m.username, disabled: !m.enabled,
  }))
}

/** Paste account names or spreadsheet columns. Never infer privileges, especially from position text. */
export function parseRoster(
  text: string, directory: Pick<ReturnType<typeof indexUnits>, 'rows' | 'roster'>, selected: string,
) {
  const names = new Map<string, Set<string>>()
  for (const unit of directory.rows) {
    for (const label of [unit.name, unit.path.replace(/\s*\/\s*/g, '/')]) {
      if (!names.has(label)) names.set(label, new Set())
      names.get(label)!.add(unit.id)
    }
  }
  const seen = new Set<string>()
  const inputs: Array<Omit<Member, 'version'>> = []
  const errors: string[] = []
  const lines = text.split(/\r?\n/).filter(line => line.trim())
  if (lines.length > 100) return { inputs, errors: ['一次最多添加 100 人，请分批提交。'] }
  lines.forEach((line, i) => {
    const [username, displayName, position, department, tags, manager, ...rest] = line.split('\t').map(cell => cell.trim())
    const skills = splitSkills(tags || '')
    const found = department && names.get(department.replace(/\s*\/\s*/g, '/'))
    let error = ''
    if (!/^[a-zA-Z0-9][a-zA-Z0-9_.-]{2,63}$/.test(username)) error = '请在第一列填写有效账号'
    else if (rest.some(Boolean)) error = '最多粘贴六列'
    else if (directory.roster.get('')?.has(username)) error = username + ' 已在组织中'
    else if (seen.has(username)) error = username + ' 重复出现'
    else if (department && !found) error = department + ' 在组织中不存在'
    else if (found && found.size > 1) error = department + ' 有多个同名部门，请填写完整路径'
    else if (displayName?.length > 80 || position?.length > 100) error = '姓名或岗位超长'
    else if (skills.length > 30 || skills.some(s => s.length > 40)) error = '限 30 个技能，每个最多 40 字'
    if (error) {
      errors.push('第 ' + (i + 1) + ' 行 · ' + error)
      return
    }
    seen.add(username)
    inputs.push({
      username, displayName: displayName || username, position: position || '', skills, enabled: true,
      role: 'MEMBER', manager: manager || '', teamIds: [], unitId: found ? [...found][0] : selected,
    })
  })
  for (const member of inputs) {
    const boss = member.manager
    if (boss === member.username) errors.push(boss + ' 不能向自己汇报')
    else if (boss && !directory.roster.get('')?.has(boss) && !seen.has(boss)) errors.push('找不到上级账号 ' + boss)
  }
  return { inputs, errors }
}

export function acceptance(group?: Group) {
  return group?.formal ? Math.round(group.accepted * 100 / group.formal) : null
}

export function projectChoices(directory: Directory, index: ReturnType<typeof indexUnits>, unitId: string, projectId: string) {
  const management = new Set(index.rows.find(u => u.id === unitId)?.ancestors)
  const roster = index.roster.get(unitId)
  const project = directory.projects.find(p => p.id === projectId)
  const previous = new Set(project?.memberIds)
  const crossUnit = ['ADMIN', 'LEADER'].includes(directory.tenant.role)
  const eligible = (member: Member) => roster?.has(member.username) ||
    member.role === 'ADMIN' || member.role === 'LEADER' ||
    (member.role === 'MANAGER' && management.has(member.unitId))
  return {
    owners: memberOptions(directory.members.filter(m => eligible(m) || m.username === project?.owner)),
    people: memberOptions(directory.members.filter(m => crossUnit || eligible(m) || previous.has(m.username))),
  }
}

/** Only accept one unambiguous column. Review the exact case-preserving names that will be invited. */
export function invitationNames(text: string, accounts: { username: string }[] = []) {
  const names = text.split(/\r?\n/).map(name => name.trim()).filter(Boolean)
  const errors: string[] = []
  if (!names.length || names.length > 50) return { names: [], errors: ['每批请填写 1 至 50 个新账号'] }
  const existing = new Set(accounts.map(account => account.username.toLowerCase()))
  const seen = new Set<string>()
  names.forEach((name, index) => {
    const key = name.toLowerCase()
    if (!/^[a-zA-Z0-9][a-zA-Z0-9_.-]{2,63}$/.test(name)) errors.push('第 ' + (index + 1) + ' 行账号格式有误')
    else if (seen.has(key)) errors.push(name + ' 重复出现')
    else if (existing.has(key)) errors.push(name + ' 已有平台账号，请勿重复邀请')
    seen.add(key)
  })
  return { names, errors }
}
