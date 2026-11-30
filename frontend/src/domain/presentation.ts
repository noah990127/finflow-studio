import { validateMatrix, type Matrix } from './heatmap.ts'
export type TaskRow = { id: string; parentId?: string; title: string; owner?: string; status?: string; start?: string; end?: string; progress?: number }
export type Presentation = { version: 1; type: 'tasks' | 'chart' | 'markdown' | 'mermaid' | 'html' | 'heatmap' | 'table'; matrix?: Matrix; fields?: Array<{key:string;label:string}>; rows?: Array<Record<string,unknown>>; title: string; tasks?: TaskRow[]; content?: string; chart?: { kind: 'bar' | 'line' | 'pie'; labels: string[]; series: Array<{ name: string; values: number[] }> } }
export function parsePresentation(text: string): Presentation {
  if (text.length > 2_000_000) throw new Error('视图文件过大，请拆分成果')
  const p = JSON.parse(text)
  if (p.version !== 1 || !['tasks','chart','markdown','mermaid','html','heatmap','table'].includes(p.type) || typeof p.title !== 'string') throw new Error('不支持的成果视图格式')
  if (p.type === 'tasks') {
    if (!Array.isArray(p.tasks) || p.tasks.length > 5000) throw new Error('任务视图最多支持5000条任务')
    const ids = new Set<string>()
    for (const task of p.tasks) {
      if (!task || typeof task.id !== 'string' || !task.id || ids.has(task.id) || typeof task.title !== 'string') throw new Error('任务编号或名称无效')
      ids.add(task.id)
      if (task.progress != null && (!Number.isFinite(task.progress) || task.progress < 0 || task.progress > 100)) throw new Error('任务进度应在0到100之间')
      for (const key of ['start','end']) if (task[key] && !/^\d{4}-\d{2}-\d{2}$/.test(task[key])) throw new Error('任务日期应为YYYY-MM-DD')
    }
    const parents = new Map<string,string>(p.tasks.map((t: TaskRow) => [t.id,t.parentId || '']))
    for (const task of p.tasks) {
      const seen = new Set<string>([task.id]); let parent = task.parentId
      while (parent) { if (!ids.has(parent) || seen.has(parent)) throw new Error('任务层级包含不存在的父任务或循环'); seen.add(parent); parent = parents.get(parent) }
    }
  } else if (p.type === 'chart') {
    const c = p.chart
    if (!c || !['bar','line','pie'].includes(c.kind) || !Array.isArray(c.labels) || c.labels.length > 1000 || !c.labels.every((v: unknown) => typeof v === 'string') || !Array.isArray(c.series) || !c.series.length || c.series.length > 20 || !c.series.every((s: any) => typeof s.name === 'string' && Array.isArray(s.values) && s.values.length === c.labels.length && s.values.every(Number.isFinite))) throw new Error('图表数据不完整')
  } else if (p.type === 'heatmap') {
    validateMatrix(p.matrix)
  } else if (p.type === 'table') {
    if (!Array.isArray(p.fields) || p.fields.length > 50 || !p.fields.every((f:any) => f && typeof f.key === 'string' && typeof f.label === 'string') || !Array.isArray(p.rows) || p.rows.length > 5000 || !p.rows.every((r:any) => r && typeof r === 'object' && !Array.isArray(r))) throw new Error('表格数据无效')
  } else if (typeof p.content !== 'string') throw new Error('视图缺少正文')
  return p
}
export function taskTree(tasks: TaskRow[], query = ''): Array<TaskRow & { children: TaskRow[] }> {
  const map = new Map(tasks.map(t => [t.id,{...t,children:[] as TaskRow[]}]))
  const keep = new Set<string>()
  for (const task of tasks) if (!query || `${task.title} ${task.owner || ''} ${task.status || ''}`.toLowerCase().includes(query.toLowerCase())) {
    let id: string | undefined = task.id
    while (id && !keep.has(id)) { keep.add(id); id = map.get(id)?.parentId }
  }
  const roots: Array<TaskRow & {children: TaskRow[]}> = []
  for (const task of map.values()) if (keep.has(task.id)) { const parent = task.parentId && map.get(task.parentId); if (parent) parent.children.push(task); else roots.push(task) }
  return roots
}
