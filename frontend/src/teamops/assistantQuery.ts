import type { AgendaEntry, MeetingResult } from './types'
import { meetingOperationRequest } from './meetingOperation.ts'

export function employeeNumbers(text: string) {
  return text.split(/[\s,，、;；]+/).filter(Boolean)
}

// No writes or directory lookups from prose. Only prefill the admin's review dialog.
export function teamInvite(text: string) {
  const match = text.trim().match(/^(?:请)?(?:帮我)?(?:把|将|添加|加入|邀请)?(?:员工)?工号[为是：:\s]*([a-zA-Z0-9_.\-,，、;；\s]+?)(?:(?:加入|加到|添加到|拉进|加进|拉到)(?:这个|本|当前|我们)?(?:团队|组织))?[。！!]?$/)
  if (!match) return ''
  const ids = employeeNumbers(match[1])
  return ids.length && ids.every(id=>/^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$/.test(id)) ? ids.join('\n') : ''
}

// Only explicit read intents can use the selected computer. No model output is executable.
const subject = /会议|日程|例会|晨会|早会|晚会|周会|月会|开会|开(?:什么|哪些|几场|几个|多少场|多少个|一场|一个)会[吗呢么]*$|有(?:什么|哪些|几场|几个|多少场|多少个|多少|一场|一个|个|场|要开的|需要参加的)?会[吗呢么]*$|哪些会|下一?场会|下个会|meetings?\b|calendar\b|schedule\b/i
const edit = /纪要|转写|记录|写一|转发|创建|取消|发送|改期|邀请|预订|开个会|预约|安排[一场个]|安排.*参加|帮我安排|帮我约|约个|删除|整理|导入|绑定|下载|总结|提取|发布|生成|设计|制作|分析|任务|待办|交办|逾期|进展|不要|不查|别查|无需|改到|改成|帮我定|(?:create|cancel|delete|reschedule|book|send|set up|summarize)\b/i
export function meetingLookup(input: string) {
  const text = input.normalize('NFKC').trim().replace(/[?!。！]+$/, '')
  // Leave less explicit management requests to the team Agent's proposal flow.
  if (meetingOperationRequest(text) || /(?:设置|设为|以后|今后|每次|配置|改成|打开).*自动|(?:挂到|归到|归入|连到|接到|接入).*项目/.test(text)) return false
  if (!edit.test(text) && /^(?:请)?(?:帮我)?(?:查一下|看看)?(?:上次|上一场|上一次|上回).{0,80}(?:会议|例会|周会|晨会|早会|月会)(?:都|主要)?(?:讨论|说|讲|决定|聊)(?:过|了)?(?:什么|啥|哪些(?:事|议题|内容)?)$/.test(text)) return true
  if (/^(?:帮我)?(?:看看|看一下|查一下)?我?今天有哪些(?:会议和待办|待办和会议)[?。]*$/.test(text)) return true
  return text.length <= 120 && subject.test(text) && !edit.test(text) &&
    /^(?:我的|今天|今日|现在|明|这周|下周|本周|昨日|昨|上午|下午|最近|目前|周|接下来|下一|下个|日程|会议|例会|my |next |today)|[查问看列找览搜显几哪有时]|日程表|meetings?\b|calendar\b/i.test(text)
}
export function followup(input: string, meetings: boolean) {
  const text = input.trim()
  if (!meetings) return text
  if (/^(?:今天|明天|昨天|本周|这周|上周|下周)?(?:和|与).{1,80}(?:有关|相关)的有哪些[？?。]*$/.test(text))
    return text.replace(/有哪些[？?。]*$/, '会议有哪些')
  const date = text.replace(/^(?:那|那么|换成|再看看|再看下|再查一下|改查)/, '').replace(/[呢吗啊？?。！!\s]+$/, '')
  return /^(?:(?:今[天日早晚]|明[天日早晚]|昨天|后天|前天|(?:本|上|下|这)?(?:周|星期)[一二三四五六日天]?)(?:上午|下午|晚上)?|上午|下午|晚上|下一场|接下来|\d{4}-\d\d-\d\d)$/.test(date)
    ? date + '有哪些会议' : text
}
// Direct connector reads share a path in both workspaces, outside model and project history.
export function workFollowup(input: string, meetings: boolean, projects: boolean) {
  if (projects && /^(那|再看)?(未|没有|没|已)?(绑定|关联)(的)?(呢|有哪些)?[?？。]*$/.test(input.trim()))
    return /(未|没有|没)/.test(input) ? '哪些项目未绑定 WeTask' : '哪些项目已绑定 WeTask'
  return followup(input, meetings)
}
// Keep other people's work, specific project searches and write requests out of the private list.
export function myWeTaskLookup(input: string) {
  const q = input.normalize('NFKC').toLowerCase().replace(/\s+/g, '').replace(/[?!。]+$/, '')
  return /^(?:请|麻烦)?(?:帮我|给我)?(?:查看|查一下|查询|看看|看一下|列出|显示)?(?:我|本人)(?:的|在|有哪些|有什么|还有哪些|所有的?|全部的?)?we[-_]?task(?:里|中|上)?(?:的|有哪些|有什么|还有哪些)?(?:全部|所有|未完成)?的?(?:待办(?:任务)?|任务|工单)(?:有哪些|列表|清单|呢)?$/.test(q)
    || /^(?:show|list)?mywe[-_]?task(?:tasks?|issues?|todos?)$/.test(q)
}
export function workQuestion(input: string) {
  const q = input.trim()
  if (q.startsWith('@') || q.length > 160) return false
  if (teamInvite(q) || meetingLookup(q) || myWeTaskLookup(q)) return true
  const compact = q.normalize('NFKC').replace(/\s+/g, '')
  if (/we[-_]?tasks?/i.test(compact) && /(项目|参与|加入|空间|projects?|任务|工单|待办|issues?)/i.test(compact)
      && !/(创建|新建|修改|删除|发布|取消|分配|提交|写入|更新|同步到|解绑|帮我绑定|开发|设计|代码|实现|不要|不用|无需|别查|不查|别列|导出|生成|分享|总结|发送|create|delete|update|donot|don\x27t)/i.test(compact)) return true
  if (/^(?:请)?(?:帮我)?(?:查一下|看看|列出)?我(?:的|(?:参与|加入|负责)(?:的|了哪些)|有哪些|有什么)项目(?:有哪些)?[?。!呢]*$/.test(compact)) return true
  if (/^(?:(?:请)?(?:帮我)?(?:找一下|查一下|搜一下|搜索|查找|检索|搜搜|找找)).{1,80}(?:会议纪要|团队资料|相关资料|决策)[？?。]?$/.test(q)) return true
  if (/^(?:(?:帮我)?(?:看一下|查一下|看看))?(?:我)?(?:今天|今日)(?:有|的)?(?:什么安排|哪些安排|怎么安排|工作安排|有哪些会议和待办|的会议和待办|有哪些待办和会议)[呢吗？?。！!]*$/.test(q)) return true
  return /^(?:(?:请|麻烦)?(?:帮我|给我)?(?:查一下|看一下|查看|列出|看看|查查)?)(?:今天先做什么|今天的重点|今日重点|今日概览|优先事项|哪些目标落后了|目标偏差|我(?:的|今天)?(?:有|还有)?(?:哪些|什么|多少)?(?:待办(?:任务)?|逾期任务|待验收任务|阻塞任务)|今天有哪些待办|本周进展|我的周报|谁有逾期任务)[呢吗？?。！!\s]*$/.test(q)
}

export function agendaItems(result: MeetingResult, local: AgendaEntry[]) {
  const from = Date.parse(result.start), until = Date.parse(result.end)
  const rows = result.items.map(row => ({ ...row }))
  for (const item of local) {
    if (result.topic && !item.title.toLowerCase().includes(result.topic.toLowerCase())) continue
    const at = Date.parse(item.start)
    if (!(at >= from && at < until)) continue
    // Combine display labels only. Never infer a binding or merge distinct events from the same provider.
    const same = rows.find(row => row.title === item.title && Date.parse(row.start) === at && !row.source.includes(item.source))
    if (same) same.source += ' / ' + item.source
    else rows.push({ ...item })
  }
  rows.sort((a,b) => Date.parse(a.start) - Date.parse(b.start))
  return result.next ? rows.slice(0,1) : rows
}
