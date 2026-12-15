import type { Member } from './types'

const columns = [
  ['账号', '帐号', '平台账号', '系统账号', '用户名', 'username'],
  ['姓名', '显示名', '姓名/显示名', 'name'],
  ['岗位', '职位', 'position'],
  ['部门', '主部门', '部门路径', 'department'],
  ['技能', 'skills'],
  ['上级账号', '直属上级', '汇报给', 'manager'],
]
const fields = new Map(columns.flatMap((labels, index) => labels.map(label => [label, index] as const)))

/** Keep original line numbers. Only unambiguous sheet columns reach the existing directory parser. */
export function prepareRoster(text: string, known: Set<string>) {
  const rows: string[] = []
  const lines: number[] = []
  const skipped: string[] = []
  const errors: string[] = []
  const result = { rows, lines, skipped, errors }
  const seen = new Map<string, string>()
  let header: number[] | undefined
  let count = 0
  if (text.length > 100000) {
    errors.push('名单内容过长，请分批粘贴。')
    return result
  }
  const source = text.split(/\r\n?|\n/)
  for (let i = 0; i < source.length; i++) {
    const raw = source[i]!
    if (!raw.trim()) continue
    const line = '第 ' + (i + 1) + ' 行 · '
    const cells = raw.includes('\t') ? raw.split('\t').map(c => c.trim())
      : /[,，]/.test(raw) ? raw.split(/[,，]/).map(c => c.trim()) : raw.trim().split(/\s+/)
    if (!header && !count) {
      const order = cells.map(c => fields.get(c.toLowerCase()) ?? -1)
      if (cells.some(cell => /密码|口令|密钥|^(?:password|passwd|secret|token)$/i.test(cell))) {
        errors.push('请移除密码、口令等敏感列，只粘贴成员资料。')
        return result
      }
      if (order.includes(0) && (cells.length > 1 || cells[0] !== 'username')) {
        if (order.includes(-1) || new Set(order).size !== order.length) {
          errors.push(line + '表头有未知或重复列，请仅保留账号、姓名、岗位、部门、技能、上级账号。')
          return result
        }
        header = order
        continue
      }
    }
    if (++count > 100) {
      errors.push('一次最多核对 100 人，请分批粘贴。')
      return result
    }
    if (cells.length > (header?.length ?? 6) || cells.some(c => /[\u0000-\u001f\u007f]/.test(c))) {
      errors.push(line + '列数或格式有误，请按表头核对。')
      continue
    }
    if (!header && cells.length > 2 && !/[\t,，]/.test(raw)) {
      errors.push(line + '空格分隔仅支持账号和姓名，多列请从表格粘贴。')
      continue
    }
    const values = Array<string>(6).fill('')
    cells.forEach((cell, index) => { values[header?.[index] ?? index] = cell })
    const username = values[0]!
    const row = values.join('\t')
    if (known.has(username)) skipped.push(line + username + ' 已在组织中')
    else if (username && seen.has(username)) {
      if (seen.get(username) === row) skipped.push(line + username + ' 重复')
      else errors.push(line + username + ' 的信息与前面不一致，请保留正确的一行。')
    } else {
      seen.set(username, row)
      rows.push(row)
      lines.push(i + 1)
    }
  }
  return result
}

// The enrollment route cannot request admin roles or edit an existing member.
export function rosterRows(members: Omit<Member,'version'>[]) {
  return members.map(({ username, displayName, unitId, position, skills, manager }) =>
    ({ username, displayName, unitId, position, skills, manager }))
}

export type RosterPreview = {
  fingerprint: string
  issues: { index: number; message: string }[]
  departments: Record<string,string>
}
