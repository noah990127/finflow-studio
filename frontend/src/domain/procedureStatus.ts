export function procedureLabel(state?: string): string {
  switch (state) {
    case 'FINALIZING': return '正在总结并固化最终流程'
    case 'PUBLISHED': return '已固化 · 重跑待验证'
    case 'READY': return '正在保存工序版本'
    case 'ARCHIVE_PENDING': return '工序归档待恢复'
    case 'REPLAY_SUCCEEDED': return '固定工序执行成功'
    case 'RECOVERY_SUCCEEDED': return '已按原业务目标恢复执行'
    case 'NEEDS_REVIEW': return '自动固化受阻 · 查看原因'
    default: return '尚未生成固定工序'
  }
}
