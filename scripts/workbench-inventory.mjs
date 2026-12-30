// Generate the Vue source inventory without evaluating any application code.
import { execFileSync } from 'node:child_process'
import { createRequire } from 'node:module'
import { readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import path from 'node:path'

const root = fileURLToPath(new URL('../',import.meta.url))
const local = createRequire(new URL('../frontend/package.json',import.meta.url))
const { parse } = local('@vue/compiler-sfc')
const { NodeTypes } = local('@vue/compiler-dom')
const src = 'frontend/src'
const args = process.argv.slice(2)
if (args.length && (args.length !== 2 || args[0] !== '--baseline'))
  throw Error('用法 node scripts/workbench-inventory.mjs [--baseline ad80b99]')
const git = (...args) => execFileSync('git',args,{cwd:root,encoding:'utf8',maxBuffer:8*1024*1024})
const base = args.length ? git('rev-parse','--verify','--end-of-options',args[1]+'^{commit}').trim() : ''

// Page names are curated. New modules still appear, even without a name.
const sections = [
  ['入口和工作区', 'App=应用入口 LoginView=登录 WorkspaceView=工作区 ProjectWorkbench=个人项目工作台 OutputsView=成果 SettingsView=设置 DataView=数据 SheetsView=表格 KnowledgeView=知识 TacitWorkspace=经验工作区 AppSidebar=侧边栏 AccountSettings=账号与隐私'],
  ['个人今日和工作安排', 'PersonalStart=个人起步 DailyDesk=今日工作 PersonalAgenda=我的日程 PersonalAnswer=个人答复 PersonalDay=个人今日 PersonalEvidenceField=交付凭证 PersonalInbox=团队待办 InboxDecision=我的决策 TeamAutoDrafts=自动草稿 WorkScheduleDialog=周期安排 WorkShareDialog=分享工作 WorkApplicationInput=工作输入 WorkExecution=工作执行 WorkResults=工作结果 WorkflowSettings=工作流设置'],
  ['对话和 AI 成员', 'AgentComposer=对话输入 AgentConversation=助手对话 AgentMessage=对话消息 AgentWorkOverview=任务执行概览 AssistantModelSettings=模型设置 AssistantPanel=个人助手 AssistantRichText=回答排版 AgentCrewDesk=AI 成员工作区 AgentCrewEditor=AI 成员编辑 CrewArtifactList=交付文件 CrewBrowserPermission=浏览器授权 CrewDeliveryCheck=交付自检 CrewGoalSources=任务资料 CrewProjectTool=项目工具 CrewSystemLibrary=常用系统 CrewWorkOptions=执行选项 CrewHandoff=交给AI成员 AgentExternal=外部操作确认 AgentPermissions=授权范围 AgentReceipts=操作回执 AgentRichReply=团队回答 AgentTaskProposal=任务提案 PromptLibrary=提示词库 ExecutionProblem=执行问题 ExecutionReceipt=执行回执 ProgressSteps=执行进度 RunTokenUsage=用量'],
  ['团队首页和组织', 'TeamWorkbench=团队入口 TeamSpace=团队导航 TeamStart=团队起步 TodayPanel=今日重点 TeamWorkload=团队分工 TeamBrief=团队助手 TeamNotices=通知 QuickFind=快速查找 TeamOrganization=组织与成员 TeamGovernance=团队治理 DirectoryEditor=成员编辑 TeamRosterDialog=成员名单 AccountInvitations=账号邀请 EmployeeEnrollment=工号添加 OrgHistory=组织记录 StaffingPanel=人员安排 ImpactPanel=协作成效 ImpactPages=成效明细 ImpactSample=样本 TeamPager=翻页'],
  ['项目、任务和决策', 'TaskDeliveries=交付记录 TeamProjects=团队项目 ProjectAnswer=项目答复 ProjectConnections=项目连接 ProjectGroups=项目群 ProjectAutomation=项目自动化 ProjectWeTask=项目工单 ObjectivePanel=目标 ObjectiveEditor=目标编辑 ObjectiveHistory=目标历史 ExecutionPlan=执行计划 TaskExplorer=任务浏览 TaskBreakdown=进展分布 TaskCollection=任务列表 TaskComposer=交办 TaskDetailPanel=任务详情 TaskSnapshot=任务快照 TaskDelegation=任务委派 TaskGuide=工作方法 ExecutionAid=AI 协助 HandoffPassages=交接 DeliveryRisks=依赖风险 StageEvidence=阶段凭证 StagePanel=阶段执行 AssigneeField=负责人 ScopeFields=范围 DecisionCenter=决策中心 DecisionComposer=发起决策 DecisionActionDialog=决策操作 DecisionRecord=决策记录 WorkReportCard=工作报告 TeamPublications=团队简报 PublicationFacts=简报依据'],
  ['会议和日程', 'MeetingsPanel=会议列表 MeetingAgenda=会议日程 MeetingAnswer=会议答复 MeetingCapture=提取纪要 MeetingDraftBatch=批量草稿 MeetingOperation=会议操作 MeetingPrep=会前准备 MeetingRecord=会议记录 MeetingRuleDialog=会议规则 MeetingSpeakers=发言人 RecordingQueue=录音队列 ProjectCalendar=项目日历 CalendarBindingDialog=日历绑定'],
  ['桌面助手和外部服务', 'DesktopAccounts=外部账号 DesktopBrowserPairing=本机配对 DesktopBusinessTeam=业务团队 DesktopDevicePanel=设备 DesktopNotifications=桌面通知 DesktopUpdateBadge=更新标记 DesktopUpdateNotice=更新提醒 DesktopUpdateStatus=更新状态 DesktopWelcome=安装引导 DevicePermissions=设备权限 WeLinkAssistant=桌面助手 WeLinkInstaller=安装包 WeLinkProjectMeetings=项目会议 WeLinkSeriesAutomation=周期会议 WeLinkTasks=助手任务 WeTaskAutomatic=自动处理工单 WeTaskCrew=工单委派 WeTaskDetail=工单详情 WeTaskFilesConsent=附件授权 WeTaskInbox=工单待办 WeTaskReview=工单审核 WeTaskScope=工单范围 ConnectorAction=连接操作 CompanyPortals=企业系统 BusinessConnectionsPanel=业务连接 ConnectionWorkspace=连接管理 BusinessWorkspace=业务工作区 BrowserAgentTasks=浏览器任务 BrowserApprovalDialog=重要操作确认 BrowserAuthorizations=站点授权 BrowserExecutionProgress=浏览器进度 BrowserLiveView=浏览器实况 BrowserTaskControls=浏览器操作 BrowserTaskHandoff=浏览器交接 ManualBrowserComponent=手动操作'],
  ['资料、画布和成果', 'ResourceTreeFolder=资料目录 ResourceWorkbench=资料工作区 ProjectLibrary=项目资料 LibraryEntryView=资料详情 FilePreview=文件预览 CitationAnchor=引用来源 ResearchReader=调研阅读 CanvasAction=画布操作 CanvasReviews=成果评审 CanvasTools=画布工具 NativeDocument=文档编辑 DocumentComparison=版本对比 OfficeCollaboration=原件协作 OfficeEditor=原件编辑 OfficeInvitations=协作邀请 DiagramPreview=图形预览 FinancialReportChart=财报图表 InteractiveFinancialReport=交互财报 BusinessChart=业务图表 HeatmapPresentation=热力图 PresentationView=演示视图 TaskPresentation=任务演示'],
  ['经验和方法', 'AcceptedMethod=验收后复用 PlaybookEditor=方法编辑 PlaybookLibrary=方法库 PrivateSnippet=个人片段 TacitArtifacts=经验成果 TacitCandidates=候选经验 TacitCitation=经验引用 TacitEntryEditor=经验编辑 TacitEvidenceReview=依据核对 TacitFields=经验字段 TacitLedger=经验记录 TacitOntology=知识结构 TacitQuestions=确认问题 TacitResultPage=经验结果 TacitScenarios=使用场景 TacitSources=资料来源'],
  ['其他模块',''],
]
const modules = new Map()
for (const [section, names] of sections) {
  for (const pair of names.split(' ').filter(Boolean)) {
    const [module,label] = pair.split('=')
    modules.set(module,{section,label})
  }
}

const fields = new Set(['input','textarea','select','el-input','el-select','el-select-v2','el-checkbox','el-radio','el-date-picker'])
const actions = new Set(['button','el-button','el-dropdown-item'])
const roles = new Set(['button','switch','tab','menuitem'])
const groups = ['操作','字段','链接与展开']
const empty = () => groups.map(() => [])
const directive = (n,name,key) => n.props.find(p => p.type === NodeTypes.DIRECTIVE && p.name === name &&
  (!key || p.arg?.content === key))
const attr = (n,key) => n.props.find(p => p.type === NodeTypes.ATTRIBUTE && p.name === key)?.value?.content
function kind(n) {
  const tag = n.tag
  if (tag === 'summary' || tag === 'a') return 2
  if (tag === 'input' && ['submit','button','reset','image'].includes(attr(n,'type'))) return 0
  if (attr(n,'type') === 'hidden') return -1
  if (fields.has(tag) || attr(n,'contenteditable') === 'true') return 1
  if (actions.has(tag) || roles.has(attr(n,'role'))) return 0
  const click = directive(n,'on','click')
  if (click?.exp && !click.modifiers.some(m => (m.content || m) === 'self')) return 0
  return -1
}
// Extract static fragments only. No v-model values, URLs, task text, or code snippets.
const literals = s => [...new Set(Array.from((s || '').matchAll(/['"`]([^'"`${}\n]{1,40})['"`]/g),m=>m[1].trim())
  .filter(v=>/\p{Script=Han}/u.test(v)))].slice(0,2).join(' / ')
const labelAttr = (n,key) => attr(n,key) || literals(directive(n,'bind',key)?.exp?.content)
function text(n) {
  let out = ''
  for (const item of n.children ?? []) {
    if (item.type === NodeTypes.TEXT) out += item.content
    else if (item.type === NodeTypes.INTERPOLATION) out += literals(item.content.content)
    else if (item.type === NodeTypes.ELEMENT && kind(item) < 0 && !['option','el-option','svg'].includes(item.tag)) out += text(item)
  }
  return out.trim()
}
const verbs = { open:'打开', show:'查看', inspect:'查看详情', detail:'详情', edit:'编辑', create:'新建', submit:'提交',
  choose:'选择', pick:'选择', change:'切换', set:'设置', select:'选择', follow:'跟进', download:'下载', save:'保存',
  remove:'移除', clear:'清空', toggle:'切换', close:'关闭', emit:'触发操作', run:'执行', navigate:'切换页面',
  copy:'复制', retry:'重试', add:'添加', apply:'应用', go:'跳转', view:'查看', send:'发送', confirm:'确认' }
function fallback(n,group) {
  const method = directive(n,'on','click')?.exp?.content || ''
  const handler = method.match(/^\s*\$?([a-zA-Z][\w]{0,32})\b/)?.[1]
  const verb = handler?.match(/^[a-z]+/)?.[0]
  const field = ({checkbox:'勾选',radio:'单选',file:'选择文件',date:'日期',number:'数字',search:'搜索'})[attr(n,'type')]
  const label = group === 0 ? (verbs[verb] || '动态操作') :
    group === 1 ? (field || (n.tag.includes('select') ? '选择项' : '输入项')) :
    n.tag === 'summary' ? '展开内容' : '打开链接'
  return label + '〔' + (handler && !verbs[verb] ? handler + ' ' : '') + 'L' + n.loc.start.line + '〕'
}
function compact(value) {
  const label = value.replace(/[；;：:]/g,'，').replace(/[|<>\[\]`*_\\]/g,' ').replace(/\s+/g,' ').trim().replace(/^[：，。·\s]+|[：，。·\s]+$/g,'')
  return label.length > 28 ? label.slice(0,27)+'…' : label
}
function inventory(file,source) {
  const { descriptor,errors } = parse(source,{filename:file,sourceMap:false})
  if (errors.length) throw errors[0]
  const columns = empty()
  const explicit = new Map()
  const nodes = []
  function walk(node,label) {
    if (node.type !== NodeTypes.ELEMENT) return
    if (node.tag === 'label') {
      label = text(node)
      if (attr(node,'for')) explicit.set(attr(node,'for'),label)
    }
    const group = kind(node)
    if (group !== -1) nodes.push({node,label,group})
    for (const child of node.children) walk(child,label)
  }
  for (const child of descriptor.template?.ast.children ?? []) walk(child)
  for (const {node:n,label,group} of nodes) {
    const candidates = [labelAttr(n,'aria-label')]
    if (group === 1) candidates.push(explicit.get(attr(n,'id')), label, labelAttr(n,'placeholder'))
    else candidates.push(text(n))
    candidates.push(labelAttr(n,'title'), labelAttr(n,'alt'))
    const value = candidates.filter(Boolean).map(compact).find(v => /\p{Script=Han}|[A-Za-z]{2}/u.test(v))
    columns[group].push(value || fallback(n,group))
  }
  return columns
}

const after = readdirSync(path.join(root,src),{recursive:true}).filter(f=>f.endsWith('.vue'))
  .map(f=>src+'/'+f.split(path.sep).join('/')).sort()
// Batch git show. A blob's byte length comes from ls-tree, never JS string
// length, because the sources contain multibyte characters. Avoid one Git
// process per component and keep argument lists short on Windows.
function baselineFiles(hash) {
  const files = new Map()
  if (!hash) return files
  const names = git('ls-tree','-rlz',hash,'--',src).split('\0').filter(line=>line.endsWith('.vue'))
    .map(line=>{
      const [header,file] = line.split('\t')
      return {file, size:Number(header.split(/\s+/).at(-1))}
    })
  for (let i=0; i<names.length; i+=32) {
    const batch = names.slice(i,i+32)
    const bytes = execFileSync('git',['show',...batch.map(({file})=>hash+':'+file)],{cwd:root,maxBuffer:32*1024*1024})
    let offset = 0
    for (const {file,size} of batch) {
      files.set(file,bytes.toString('utf8',offset,offset+size))
      offset += size
    }
    if (offset !== bytes.length) throw Error('基线源码字节数不匹配')
  }
  return files
}
const before = baselineFiles(base)
const rows = []
for (const file of after) {
  const source = readFileSync(path.join(root,file),'utf8')
  const current = inventory(file,source)
  const previous = before.get(file)
  const old = previous === source ? current : previous ? inventory(file,previous) : empty()
  const name = path.basename(file,'.vue')
  const {label,section} = modules.get(name) ?? {section:'其他模块',label:'工作台组件'}
  rows.push({file,label,name,section,current,old})
}
const removed = [...before.keys()].filter(f=>!after.includes(f))
const deleted = removed.map(file=>inventory(file,before.get(file)))
const totals = arrays => groups.map((_,i)=>arrays.reduce((n,a)=>n+a[i].length,0))
const sum = a => a.reduce((x,y)=>x+y,0)
const compared = (old,current) => base ? old+' → '+current : String(current)
const overall = totals(rows.map(r=>r.current))
const prior = totals([...rows.map(r=>r.old),...deleted])
const docs = [
  '# 工作台页面、操作与字段清单','',
  '按源文件逐个检查，点击模块名可打开对应代码。检索控件文字或文件名可定位具体入口。','',
  '## 统计口径','',
  '- 每个 Vue 文件一行。按钮、菜单项和点击操作归入操作，输入框、选择器和勾选框归入字段，链接和折叠标题单列。',
  '- 数字按模板定义统计。条件分支分别计数，循环模板只计一次，同名定义用 × 标数量。组件复用、运行时生成内容和第三方编辑器内部控件不重复展开。',
  '- 标签优先取无障碍名称、静态文字、表单标签、提示和标题。动态内容仅摘录固定文字，缺少文字时标出操作与源码行号。长标签最多显示 28 字。',
  '- 这些数字不能衡量首屏可见按钮数量或操作步数。需要结合员工角色、数据状态和实际页面走查。','',
  ...(base ? ['基线 `'+base.slice(0,7)+'` → 当前源码。每行最后一列为三组定义的总数。',''] : ['每行最后一列为三组定义的总数。','']),
  '| 模块数 | '+groups.join(' | ')+' | 定义合计 |',
  '| --- | --- | --- | --- | --- |',
  '| '+[compared(before.size,after.length),...overall.map((v,i)=>compared(prior[i],v)),compared(sum(prior),sum(overall))].join(' | ')+' |','',
  '在仓库根目录运行 `node scripts/workbench-inventory.mjs'+(base ? ' --baseline '+base.slice(0,7) : '')+'` 可重新生成。依赖来自前端工程。','',
]

function cell(values) {
  const counts = new Map()
  for (const label of values) counts.set(label,(counts.get(label) || 0)+1)
  if (!counts.size) return '—'
  return '**'+values.length+'** · '+Array.from(counts,([label,n])=>label+(n>1?' ×'+n:'')).join('、')
}
// Compare multisets per control kind. Renames and relabelled dynamic
// controls are changes in the template, not proof a user capability vanished.
function difference(left,right) {
  return left.flatMap((values,kind)=>{
    const remaining=right[kind].map(key)
    return values.filter(v=>{
      const index=remaining.indexOf(key(v))
      if (index<0) return true
      remaining.splice(index,1)
      return false
    })
  })
}
const key=label=>label.replace(/〔L\d+〕/g,'').replace(/ L\d+〕/g,'〕')
if (base) {
  const changes=rows.map(row=>[row.name,difference(row.old,row.current),difference(row.current,row.old)])
    .filter(([,out,added])=>out.length || added.length)
  docs.push('## 在用页面的入口变动','','配合[逐页取舍](workbench-daily-redesign.md)使用。按同一文件、同类控件和标签逐项相抵。改名、移位、条件渲染变化也会产生差异。整页退出的控件见文末。','',
    '| 模块 | 原有标签减少或换名 | 新增或调整后的标签 |','| --- | --- | --- |')
  for (const [name,out,added] of changes) docs.push('| '+[name,cell(out),cell(added)].join(' | ')+' |')
  docs.push('')
}
for (const [section] of sections) {
  const members = rows.filter(row=>row.section===section)
  if (!members.length) continue
  docs.push('## '+section+'（'+members.length+'）','','| 模块 | '+groups.join(' | ')+' | 合计 |','| --- | --- | --- | --- | --- |')
  for (const {file,label,name,current,old} of members) {
    const link = '['+(name==='AgentConversation' ? (file.includes('/teamops/') ? '团队对话' : '个人对话') : label)+' · '+name+'](../'+file+')'
    docs.push('| '+[link,...current.map(cell),compared(sum(totals([old])),sum(totals([current])))].join(' | ')+' |')
  }
  docs.push('')
}
if (removed.length) {
  docs.push('## 已退出主流程并移除的旧页面与组件（'+removed.length+'）','','下面为基线控件，当前页面已无这些定义。','',
    '| 旧模块 | '+groups.join(' | ')+' | 合计 |','| --- | --- | --- | --- | --- |')
  removed.forEach((file,i)=>{
    const name=path.basename(file,'.vue')
    docs.push('| '+[name,...deleted[i].map(cell),sum(totals([deleted[i]]))+' → 0'].join(' | ')+' |')
  })
  docs.push('')
}
writeFileSync(path.join(root,'docs/workbench-control-inventory.md'),docs.join('\n'))
console.log(after.length+' modules, '+sum(overall)+' control definitions')
