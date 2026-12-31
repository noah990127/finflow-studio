import type { LoadIntent } from './workload'
import type { Directory, TaskScope, Tenant } from './types'

export type Action = 'workload' | 'goal' | 'task' | 'decide' | 'review' | 'help' | 'claim' | 'mine' | 'risk'
  | 'connect' | 'project' | 'capture' | 'meetings' | 'batch' | 'invite' | 'member' | 'device' | 'methods' | 'myWeek' | 'teamWeek'
export type Destination =
  | { action: Action }
  | { action: 'workloadView'; request: LoadIntent }
  | { action: 'employees'; seed: string }
  | { action: 'openProject' | 'connectProject'; id: string }
  | { action: 'tasks'; scope: TaskScope; query?: string }

type Shortcut = { action: Action; label: string; detail: string; terms: string[] }
export type Choice = { key: string; label: string; detail: string; target: Destination; type: 'action' | 'project' | 'person' | 'unit' | 'query' }

export function canLead(directory: Directory) {
  return ['ADMIN', 'LEADER', 'MANAGER'].includes(directory.tenant.role) || canAssignTasks(directory)
}

export function canAssignTasks(directory: Directory) {
  return directory.managedUnits.length > 0 || directory.managedProjects.length > 0
}

// Use the server's current management scope. A tenant role alone is not a
// grant, and a project owner can have the same MEMBER role as their peers.
export function teamLanding(directory: Directory, entry?: string) {
  if (entry === 'workload' && canAssignTasks(directory)) return 'workload'
  if (entry === 'tasks' || personalTeamEntry(entry)) return 'tasks'
  return canLead(directory) ? 'overview' : 'tasks'
}

// Older bookmarks are filters on this team's task list. Never start a report
// on page load. A report needs the user's explicit action.
export function personalTeamEntry(entry?: string) {
  return entry === 'mine' || entry === 'myWeek'
}

// Claims and progress are owner-only. A weekly report must also include
// collaboration, review and stage assignments, with no stale owner filter.
export function personalTeamFilter(action: 'claim' | 'mine' | 'myWeek', actor: string) {
  return {
    scope: action === 'myWeek' ? {} : { owner: actor },
    status: action === 'claim' ? 'PENDING_CLAIM' : 'OPEN',
  }
}

// While the directory loads the user can follow another link. Only normalize
// this team's stale entry, preserving any authorized task or meeting target.
export function withoutWorkloadEntry(hash: string, tenant: string) {
  const prefix = '#/team?'
  if (!hash.startsWith(prefix)) return
  const query = new URLSearchParams(hash.slice(prefix.length))
  if (query.get('entry') !== 'workload' || (query.has('tenant') && query.get('tenant') !== tenant)) return
  query.delete('entry')
  query.set('tenant', tenant)
  return prefix + query
}

// A change of scope must drop a previously selected employee, report or
// project. Directory updates and unordered sets alone should not reset work.
export function managementScopeKey(directory: Directory) {
  return JSON.stringify([directory.tenant.id, directory.tenant.role,
    [...directory.managedUnits].sort(), [...directory.managedProjects].sort()])
}

export function actionsFor(directory: Directory, platformAdmin: boolean) {
  const admin = directory.tenant.role === 'ADMIN'
  const lead = canLead(directory)
  const manage = canAssignTasks(directory)
  const actions: Shortcut[] = []
  const offer = (action: Action, label: string, detail: string, ...terms: string[]) =>
    actions.push({ action, label, detail, terms })
  if (admin) {
    offer('batch', '批量添加成员', '粘贴已有账号名单，先核对再添加', '批量导入成员', '批量添加', '导入名单', '导入团队')
    offer('member', '添加成员', '按工号或已开通账号加入组织', '加人', '加同事', '添加同事', '添加团队成员')
    if (platformAdmin) offer('invite', '邀请新账号', '为没有账号的同事生成邀请链接', '邀请同事', '邀请账号', '新建账号')
  }
  if (manage) {
    offer('task', '安排任务', '描述交付内容，核对后再派发', '交办', '新建任务', '派单', '派任务', '下发任务')
    offer('workload','团队分工','查看工作量、跟进逾期、回复求助或安排任务','成员负载','成员工作量','工作量','忙闲','谁有空','分工看板')
    offer('goal', '定目标', '从目标生成分工建议，跟踪执行', '制定目标', '分工', '拆分目标', '目标拆解')
    offer('connect', '项目连接', directory.managedProjects.length ? '绑定会议、WeLink 群和 WeTask，设置提醒' : '先创建项目，再绑定会议、WeLink 群或 WeTask',
        '绑定会议', '绑定周期会议', '周期会议', '绑定周期性会议', 'WeTask', '绑定例会', '关联会议', '绑定周会', '周期会', '绑定WeTask', '绑定群', '关联群',
        '关联WeTask', '绑定项目', 'Outlook', '会前简报', '会后自动派单', '项目提醒', '关联日程')
    if (directory.managedUnits.length) offer('project', '新建项目', '选择负责人和一起工作的人', '创建项目', '建项目', '立项')
  }
  if (lead) {
    offer('teamWeek', '团队周报', '汇总本组织可见任务近七天的变化，附引用', '生成团队周报', '查看团队周报')
    offer('decide', '待我决策', '查看需要我拍板的事项', '拍板', '我的决策')
    offer('help', '等我协调', '查看需要我帮助的任务', '处理阻塞', '待协调')
    offer('risk', '风险任务', '查看阻塞、逾期等风险', '项目风险', '看风险')
  }
  offer('myWeek', '我的周报', '只看本组织与我相关的任务，生成近七天草稿', '个人周报', '生成个人周报', '生成我的周报', '查看我的周报')
  offer('mine', '更新我的进展', '找到我负责的工作，报进度或求助', '报进度', '汇报进度', '汇报进展', '更新进展', '提交验收', '求助')
  offer('claim', '待我认领', '查看分给我的新任务', '认领任务', '我的待认领')
  offer('review', '等我验收', '核对已经提交的成果', '待我验收', '验收任务')
  if (manage || ['ADMIN','LEADER'].includes(directory.tenant.role))
    offer('capture', '整理会议', '录音或导入转写，提取行动项', '记录会议', '开会', '生成纪要', '整理纪要', '录音')
  offer('meetings', '查看会议', '查找日程、会议记录和纪要', '会议纪要', '我的会议')
  offer('device', '桌面助手', '管理本机 WeLink 和浏览器权限', '浏览器助手', 'WeLink 助手', '配对电脑', '绑定电脑', '连接WeLink', '绑定WeLink', '从WeLink导入', 'WeLink CLI')
  offer('methods', '项目方法库', '查找团队已沉淀的经验', '方法库', '复用方法')
  return actions
}

function normalize(s: string) {
  return s.normalize('NFKC').trim().toLowerCase().replace(/\s+/g, '')
}

// A short explicit navigation intent can open a form. Never parse free-form work as a command.
export function shortcutFor(text: string, actions: Shortcut[]) {
  const input = normalize(text).replace(/^(?:请)?(?:帮我|我要|我想|我需要)?(?:打开|进入)?/, '').replace(/[。!]+$/, '')
  if (!input) return
  return actions.find(a => [a.label, ...a.terms].some(term => normalize(term) === input))
}

export function choicesFor(directory: Directory, platformAdmin: boolean, input: string, connections = false): Choice[] {
  const term = normalize(input)
  const result: Choice[] = []
  const managed = new Set(directory.managedProjects)
  const actions = actionsFor(directory, platformAdmin)
  const exact = shortcutFor(input, actions)
  const matches = (...values: string[]) => !term || values.some(s => normalize(s).includes(term))
  const people = new Map(directory.members.map(m => [m.username, m.displayName || m.username]))
  const units = new Map(directory.units.map(u => [u.id, u.name]))
  if (!connections) {
    for (const a of actions) {
      if (a !== exact && !matches(a.label, a.detail, ...a.terms)) continue
      result.push({ key: a.action, type: 'action', label: a.label, detail: a.detail, target: { action: a.action } })
    }
    if (!term) {
      const joined = directory.members.filter(m => m.enabled && m.accountEnabled !== false).length > 1
      const order: Action[] = canLead(directory)
        ? [...(!joined ? ['member', 'batch'] as const : []), 'task','goal','connect','capture','decide','teamWeek','review','help']
        : ['mine','claim','review','myWeek','meetings','device']
      return order.map(key => result.find(r => r.key === key)).filter((v): v is Choice => !!v).slice(0, 6)
    }
    if (exact) result.sort((a, b) => Number(b.key === exact.action) - Number(a.key === exact.action))
  }
  for (const p of directory.projects) {
    if (connections && !managed.has(p.id)) continue
    const owner = people.get(p.owner) || p.owner
    if (matches(p.name, owner, p.owner)) {
      result.push({ type: 'project', key: 'project-' + p.id, label: p.name,
        detail: [units.get(p.unitId) || directory.tenant.name, '负责人 ' + owner, connections ? '项目连接' : '查看项目'].join(' · '),
        target: { action: connections ? 'connectProject' : 'openProject', id: p.id } })
    }
  }
  if (connections) return result
  for (const m of directory.members) {
    if (!m.enabled || m.accountEnabled === false || !matches(m.displayName, m.username)) continue
    result.push({ key: 'user-' + m.username, type: 'person', label: (m.displayName || m.username) + ' · ' + m.username,
      detail: (units.get(m.unitId) || directory.tenant.name) + ' · 查看负责的任务', target: { action: 'tasks', scope: { owner: m.username } } })
  }
  for (const unit of directory.units) {
    if (matches(unit.name)) result.push({ key: 'unit-' + unit.id, type: 'unit', label: unit.name,
      detail: '查看部门或团队任务', target: { action: 'tasks', scope: { unitId: unit.id } } })
  }
  // Exact names take precedence over substring matches in larger organizations.
  const rank = (r: Choice) => r.key === exact?.action ? 0 : normalize(r.label.split(' · ')[0]!) === term ? 1 : r.type === 'action' ? 2 : 3
  result.sort((a, b) => rank(a) - rank(b))
  const search: Choice = { key: 'query', type: 'query', label: '搜索相关任务', detail: '在当前组织按标题或描述查找',
    target: { action: 'tasks', scope: {}, query: input.trim() } }
  result.splice(exact ? 1 : 0, 0, search)
  return result
}

// A bookmark is never a grant. A direct link to an unavailable tenant must show the access error.
export function landingTenant(visible: Pick<Tenant, 'id'>[], explicit: string, previous: string) {
  if (explicit) return visible.find(t => t.id === explicit)?.id ?? ''
  return visible.find(t => t.id === previous)?.id || visible[0]?.id || ''
}
