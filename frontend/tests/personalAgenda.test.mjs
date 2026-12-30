import test from 'node:test'
import assert from 'node:assert/strict'
import { personalList, personalRoute } from '../src/teamops/teamAgent.ts'

test('personal schedule and inbox lookups need no last organization, including the first login', () => {
  for (const [kind, prompts] of [
    ['meetings', ['今天有哪些会议', '2026-05-13有哪些会议', '看看我的 WeLink 会议', '明天下午有会吗？', '下周一的日程', '我现在有哪些会议', '本周和预算相关的会议有哪些']],
    ['wetask', ['我有哪些 WeTask 待办', 'WeTask 待办', '列出我的 WeTask 任务', '查一下 WeTask 工单', '我在WeTask里有哪些待办']],
    ['inbox', ['查看我的待办', '我还有什么待办', '我的待办有哪些？']],
    ['today', ['今天有哪些会议和待办', '看看我今天的待办和会议', '我有哪些会议和待办', '我的 WeLink 会议和 WeTask 待办']],
  ]) {
    for (const prompt of prompts) {
      assert.equal(personalList(prompt), kind, prompt)
      assert.equal(personalRoute(prompt, false), 'read', prompt)
    }
  }
})

test('never turn scoped reads, writes, evidence questions or a delegation into an unscoped personal list', () => {
  for (const query of ['我有哪些 WeTask 项目', '哪些项目还没有绑定', '今天团队的会议', '陈工的会议有哪些', '上次采购例会讨论了什么',
    'WeTask 采购项目的任务', '我有哪些项目任务', '查一下陈工的 WeTask 待办', '取消预约会议', '帮我分析我的待办并排序',
    '把会议绑定到项目', '我的 WeTask 工单提交了吗', '今天会议冲突怎么办', '帮我发 WeLink 会议通知', '@小林 今天有哪些会议']) {
    assert.equal(personalList(query), '', query)
  }
})
