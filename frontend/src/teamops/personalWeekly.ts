import type { Brief, Tenant } from './types'

// Never inherit a team-wide prompt or a previous task's owner/project filters.
export const personalWeekRequest = Object.freeze({ q: '生成周报', mine: true })

// Pick a sole team only on first entry. Losing a membership during review must
// not silently replace the report with another team's data.
export function weeklyTeam(teams: Tenant[], previous?: string) {
  if (previous === undefined && teams.length === 1) return teams[0]
  return teams.find(team => team.id === previous)
}

export function weeklyLabel(team: Tenant, teams: Tenant[]) {
  return teams.some(row => row.name === team.name && row.id !== team.id)
    ? team.name + ' · ' + team.id.slice(-8) : team.name
}

export function verifiedWeekly(brief: Brief, team: Tenant) {
  // TeamWorkReport.create writes an exact two-part scope for a personal week.
  // Do not render a guide, a team-wide fallback or a narrowed report by mistake.
  if (brief.filter !== 'WEEK' || brief.owner || brief.unitId || brief.projectId
      || brief.report?.scope !== team.name + ' · 与我相关的任务') {
    throw new Error('未能核实本人周报的范围，请刷新重试。')
  }
  return brief
}
