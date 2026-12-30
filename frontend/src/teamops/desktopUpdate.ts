import type { DesktopDevice, DesktopUpdate } from './welink'

type Tone = 'neutral' | 'active' | 'ok' | 'warning' | 'available'
const stages = ['下载', '校验', '准备', '停止任务', '安装重启']
const phaseNumber: Record<string, number> = { DOWNLOADING: 0, VERIFYING: 1, PREPARING: 2, WAITING: 3, INSTALLING: 4 }

function size(bytes: number) {
  if (bytes < 1024) return bytes + ' B'
  return bytes >= 1048576 ? (bytes / 1048576).toFixed(1) + ' MiB' : (bytes / 1024).toFixed(1) + ' KiB'
}

function duration(seconds: number) {
  return seconds < 60 ? Math.max(1, Math.ceil(seconds)) + ' 秒' : Math.ceil(seconds / 60) + ' 分钟'
}

// Never extrapolate beyond a fresh speed sample. The package has to be
// verified, tested and installed after the final byte arrives.
function transfer(status: DesktopUpdate, age: number) {
  const { downloadedBytes: done, totalBytes: total, bytesPerSecond: speed } = status
  if (age > 15000) return { estimate: '等待助手上报最新下载进度' }
  if (done == null || !total || total < done || done < 0) return { estimate: '暂时无法估算下载时间' }
  const amount = size(done) + ' / ' + size(total)
  if (done === total) return { amount, estimate: '下载即将完成，等待校验' }
  if (!speed || speed <= 0) return { amount, estimate: done ? '等待下载继续，剩余时间待估算' : '正在估算下载时间' }
  return { amount: amount + ' · ' + size(speed) + '/s', estimate: '下载约剩 ' + duration((total - done) / speed) }
}

const phases: Record<string, [string, Tone, string?]> = {
  STARTED: ['已开启更新提醒', 'neutral', '助手只自动检查版本，确认后才会下载安装。'],
  CHECKING: ['正在检查更新', 'active'],
  AVAILABLE: ['有新版桌面助手', 'available', '点击“立即更新”将结束这台助手正在执行的任务并重启助手。请先保存工作，已提交的操作不会撤销。'],
  CURRENT: ['已是最新版本', 'ok'],
  UPDATED: ['更新成功', 'ok', '新版已连接，继续使用原有配对。'],
  UNPUBLISHED: ['暂无已发布的安装包', 'neutral', '助手会定期检查。'],
  DOWNLOADING: ['正在下载更新', 'active', '校验通过后会结束助手任务，自动安装并重启助手。'],
  VERIFYING: ['正在校验安装包', 'active', '正在核对文件和企业签名。'],
  PREPARING: ['正在准备更新', 'active', '正在解压并检查新版运行环境。'],
  WAITING: ['正在停止助手任务', 'active', '正在关闭助手专用浏览器并释放文件，无需手动清理进程。'],
  INSTALLING: ['正在安装并重启', 'active', '助手会自动重新连接。你可以继续使用工作台，无需重新配对或运行安装包。'],
  DEFERRED: ['已推迟更新', 'neutral', '当前版本继续运行。可重新检查，再确认更新。'],
  CHECK_FAILED: ['检查更新失败', 'warning', '请检查公司内网连接，然后重新检查。'],
  DOWNLOAD_FAILED: ['下载更新失败', 'warning', '请检查网络和磁盘空间，然后重新检查。'],
  VERIFY_FAILED: ['安装包校验失败', 'warning', '已停止安装，请联系管理员检查安装包和企业签名。'],
  INSTALL_FAILED: ['更新未完成', 'warning', '请检查磁盘空间和终端策略，然后重新检查。'],
  RETAINED: ['新版未生效', 'warning', '原版本已重新连接。可重新检查，再确认更新。'],
  INCOMPATIBLE: ['未安装此版本', 'warning', '发布版本较旧或授权范围已变化，请联系管理员核对。'],
  SETUP_REQUIRED: ['无法检查新版', 'warning', '请联系管理员检查企业安装包。'],
  MANUAL: ['本次运行不检查更新', 'neutral', '更新提醒需要企业签名版并开启登录自启。'],
}
const limits: Record<string, number> = { CHECKING: 2, DOWNLOADING: 32, VERIFYING: 10,
  PREPARING: 20, WAITING: 3, INSTALLING: 3, STARTED: 8, UPDATED: 12 * 60, CURRENT: 7 * 60 }

// A button belongs to the reported package on this exact computer. Replace
// it when polling changes the release, device or pairing during a click.
export function updateRevision(device: DesktopDevice) {
  return JSON.stringify([device.id, device.fingerprint, device.update?.offer, device.update?.reportedAt])
}

export function updateView(device: DesktopDevice, now = Date.now(), rejected = '') {
  const status = device.state === 'ACTIVE' ? device.update : undefined
  const phase = status?.phase ?? ''
  const age = now - Date.parse(status?.reportedAt ?? '')
  let [label, tone, detail] = Object.hasOwn(phases, phase) ? phases[phase] :
    ['暂无更新信息', 'neutral' as Tone, '等待助手上报。旧版助手可在本机设置中查看版本。']
  const old = !Number.isFinite(age) || age > (limits[phase] ?? 720) * 60000
  const restarting = phase === 'INSTALLING' || phase === 'WAITING'
  const switching = restarting && !old
  // The installer can be offline during file replacement. Once its last
  // report expires, never keep animating progress or infer a successful boot.
  const recovering = restarting && old && !device.online && age <= 15 * 60000
  if (recovering) {
    label = '还没收到助手重启结果'
    detail = '正在自动检查原设备。请确认电脑已联网，若助手已退出，从开始菜单打开桌面助手即可，无需重新配对。'
    tone = 'warning'
  } else if (status && (!device.online && !switching || old)) {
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
  const offered = phase === 'AVAILABLE' && !old && eligible && typeof status?.offer === 'string' &&
    /^[0-9a-f]{64}$/.test(status.offer)
  const refreshNeeded = offered && !pending && rejected === updateRevision(device)
  if (refreshNeeded) {
    label = '更新请求未确认'
    detail = '请重新检查当前版本，再决定是否更新。重新检查不会安装。'
    tone = 'warning'
  } else if (pending) {
    label = '请求已发送，等待助手响应'
    detail = '无需重复点击。'
    tone = 'active'
  } else if (offered && expired) {
    label = '上次请求已过期，仍有新版'
  } else if (expired) {
    label = '未收到助手响应'
    detail = '请确认所选电脑的助手正在后台运行，然后重试。'
    tone = 'warning'
  }
  const retry = refreshNeeded || expired || ['CHECK_FAILED', 'DOWNLOAD_FAILED', 'VERIFY_FAILED',
    'INSTALL_FAILED', 'DEFERRED', 'RETAINED', 'INCOMPATIBLE'].includes(phase)
  const install = offered && !pending && !!control && !refreshNeeded
  if (tone === 'available' && !install) {
    detail = control ? '请重新检查，获取当前可用版本。' : '这台设备暂不支持在线更新，请使用企业安装包。'
    tone = 'neutral'
  }
  const action = install ? '立即更新' : retry ? '重新检查' : '立即检查更新'
  const enabled = (control === 'READY' || expired || (install && control === 'COOLDOWN')) && tone !== 'active'
  const hint = eligible && !control && phase !== 'AVAILABLE' ? '等待助手连接。若版本过旧，请安装新版企业标准版。'
    : control === 'COOLDOWN' && !install ? '请稍等几秒再试。' : ''
  const progress = !pending && tone === 'active' && phase === 'DOWNLOADING' && Number.isInteger(status?.progress)
    ? Math.max(0, Math.min(99, status!.progress!)) : null
  const updating = tone === 'active'
  const recentSuccess = status?.updatedAt && status.updatedVersion === status.version &&
    now - Date.parse(status.updatedAt) < 12 * 3600000
  const notice = install ? 'available' : updating ? 'active' : recovering ? 'recovering' :
    expired ? 'failure' :
    tone === 'warning' && !old ? 'failure' : recentSuccess && !old && device.online &&
      (phase === 'UPDATED' || phase === 'CURRENT' || phase === 'STARTED') ? 'success' : ''
  const step = updating && !pending && Object.hasOwn(phaseNumber, phase) ? phaseNumber[phase] : -1
  const sample = status && progress !== null ? transfer(status, age) : null
  const entered = Date.parse(status?.phaseStartedAt ?? status?.reportedAt ?? '')
  const elapsed = step >= 0 && Number.isFinite(entered) && now >= entered + 10000
    ? '本阶段已用 ' + duration((now - entered) / 1000) : ''
  const nextCheck = status && !old && device.online && device.runtimeMode === 'LOGIN' && !pending && !expired &&
    ['STARTED', 'UPDATED', 'RETAINED', 'CURRENT', 'CHECK_FAILED', 'UNPUBLISHED', 'DOWNLOAD_FAILED', 'VERIFY_FAILED',
      'INSTALL_FAILED', 'INCOMPATIBLE', 'DEFERRED'].includes(phase)
    ? nextWindow(status, now) : ''
  return { label, tone, detail, progress, updating, notice, switching, recovering, action, enabled, hint, retry, install,
    stages, step, elapsed, transfer: sample, nextCheck }
}

function nextWindow(status: DesktopUpdate, now: number) {
  const start = Date.parse(status.reportedAt)
  const first = ['STARTED', 'UPDATED', 'RETAINED'].includes(status.phase)
  const earliest = start + (first ? 1 : 240) * 60000
  const latest = start + (first ? 5 : 360) * 60000
  if (now > latest) return '等待下次检查回报'
  const clock = (t: number) => {
    const d = new Date(t)
    return (d.toDateString() !== new Date(now).toDateString() ? '明天 ' : '') + d.toTimeString().slice(0, 5)
  }
  return '下次自动检查预计 ' + clock(earliest) + ' 至 ' + clock(latest)
}

function labelFor(phase: string) {
  return Object.hasOwn(phases, phase) ? phases[phase]![0] : '暂无更新信息'
}

// A check must never turn into consent if a poll delivers an offer while the
// user is clicking. Only the install button supplies the exact displayed offer.
export function updateRequest(device: DesktopDevice, displayed: string, offer: string | null, now = Date.now(), rejected = '') {
  if (displayed !== updateRevision(device)) return
  const view = updateView(device, now, rejected)
  if (!view.enabled || !device.id || !device.fingerprint) return
  const base = '/devices/' + encodeURIComponent(device.id) + '/update/'
  const body = { confirmed: true, fingerprint: device.fingerprint }
  if (offer === null && !view.install) return { path: base + 'check', body }
  if (view.install && offer && offer === device.update?.offer) {
    return { path: base + 'install', body: { ...body, offer } }
  }
}
