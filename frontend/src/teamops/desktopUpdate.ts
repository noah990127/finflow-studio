import type { DesktopDevice } from './welink'

type Tone = 'neutral' | 'active' | 'ok' | 'warning'
const phases: Record<string, [string, Tone, string?]> = {
  STARTED: ['自动更新已开启', 'neutral', '后台启动后 1～5 分钟内首次检查，此后每 4～6 小时检查。'],
  CHECKING: ['正在检查更新', 'active'],
  CURRENT: ['已是最新版本', 'ok'],
  UPDATED: ['更新成功', 'ok', '新版助手已启动并连接工作台。'],
  UNPUBLISHED: ['暂无已发布的安装包', 'neutral', '助手会定期检查。'],
  DOWNLOADING: ['正在下载更新', 'active', '可以继续工作，任务结束后再安装。'],
  VERIFYING: ['正在校验安装包', 'active', '正在核对文件和企业签名。'],
  PREPARING: ['正在准备更新', 'active', '正在解压并检查新版运行环境。'],
  WAITING: ['等待任务结束', 'active', '电脑空闲后会自动安装，无需停止任务或关闭浏览器。'],
  INSTALLING: ['正在安装并重启', 'active', '助手会短暂离线，请等待新版重新连接。'],
  DEFERRED: ['已推迟更新', 'neutral', '当前版本继续运行，下次检查时自动重试。'],
  CHECK_FAILED: ['检查更新失败', 'warning', '请检查网络和公司内网连接，助手会自动重试。'],
  DOWNLOAD_FAILED: ['下载更新失败', 'warning', '请检查网络和磁盘空间，助手会自动重试。'],
  VERIFY_FAILED: ['安装包校验失败', 'warning', '已停止安装，请联系管理员检查安装包和企业签名。'],
  INSTALL_FAILED: ['更新未完成', 'warning', '请检查磁盘空间和终端策略，助手会自动重试。'],
  RETAINED: ['新版未生效', 'warning', '原版本已重新连接，助手会稍后重试。'],
  INCOMPATIBLE: ['未安装此版本', 'warning', '发布版本较旧或授权范围已变化，请联系管理员核对。'],
  SETUP_REQUIRED: ['无法开启自动更新', 'warning', '请联系管理员检查企业安装包。'],
  MANUAL: ['本次运行不自动更新', 'neutral', '自动更新需要企业签名版并开启登录自启。'],
}
const limits: Record<string, number> = { CHECKING: 2, DOWNLOADING: 32, VERIFYING: 10,
  PREPARING: 20, WAITING: 17, INSTALLING: 3, STARTED: 8, UPDATED: 12 * 60, CURRENT: 7 * 60 }

export function updateView(device: DesktopDevice, now = Date.now()) {
  const status = device.state === 'ACTIVE' ? device.update : undefined
  const phase = status?.phase ?? ''
  const age = now - Date.parse(status?.reportedAt ?? '')
  let [label, tone, detail] = Object.hasOwn(phases, phase) ? phases[phase] :
    ['暂无更新信息', 'neutral' as Tone, '等待助手上报。旧版助手可在本机设置中查看版本。']
  const old = !Number.isFinite(age) || age > (limits[phase] ?? 720) * 60000
  const switching = phase === 'INSTALLING' && !old
  if (status && (!device.online && !switching || old)) {
    label = device.online ? '更新状态待确认' : '离线，等待重新连接'
    detail = '上次状态 · ' + labelFor(phase)
    tone = 'neutral'
  } else if (status && device.online && device.runtimeMode === 'MANUAL' && phase !== 'MANUAL') {
    [label, tone, detail] = phases.MANUAL
  }
  const eligible = !!status && device.online && device.runtimeMode === 'LOGIN' &&
    phase !== 'MANUAL' && phase !== 'SETUP_REQUIRED'
  const control = eligible ? device.updateControl : null
  const pending = control === 'PENDING'
  const expired = control === 'EXPIRED'
  if (pending) {
    label = '已请求检查，等待本机响应'
    detail = '助手收到请求后会自动检查，无需重复点击。'
    tone = 'active'
  } else if (expired) {
    label = '未收到助手响应'
    detail = '请确认所选电脑的助手正在后台运行，然后重试。'
    tone = 'warning'
  }
  const retry = expired || ['CHECK_FAILED', 'DOWNLOAD_FAILED', 'VERIFY_FAILED',
    'INSTALL_FAILED', 'DEFERRED', 'RETAINED', 'INCOMPATIBLE'].includes(phase)
  const action = retry ? '重试更新' : '立即检查更新'
  const enabled = (control === 'READY' || expired) && tone !== 'active'
  const hint = eligible && !control ? '等待助手连接。旧版需先自动升级一次，或安装新版企业标准版。'
    : control === 'COOLDOWN' ? '请稍等几秒再试。' : ''
  const progress = !pending && tone === 'active' && phase === 'DOWNLOADING' && Number.isInteger(status?.progress)
    ? Math.max(0, Math.min(99, status!.progress!)) : null
  const updating = tone === 'active'
  const recentSuccess = status?.updatedAt && status.updatedVersion === status.version &&
    now - Date.parse(status.updatedAt) < 12 * 3600000
  const notice = updating && (pending || phase !== 'CHECKING') ? 'active' :
    expired ? 'failure' :
    tone === 'warning' && !old ? 'failure' : recentSuccess && !old && device.online &&
      (phase === 'UPDATED' || phase === 'CURRENT' || phase === 'STARTED') ? 'success' : ''
  return { label, tone, detail, progress, updating, notice, switching, action, enabled, hint, retry }
}

function labelFor(phase: string) {
  return Object.hasOwn(phases, phase) ? phases[phase]![0] : '暂无更新信息'
}
