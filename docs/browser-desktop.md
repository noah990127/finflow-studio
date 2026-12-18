# 员工电脑上的个人浏览器

个人工作台的网页 Agent 和结构化浏览器操作在员工电脑的独立 Chromium 窗口执行。不会接管平时打开的标签页。网页显示任务进度、人工待办和审批。登录、短信验证和接管在电脑窗口完成。

## 使用

1. 在「网站授权与审计 → 本机浏览器 → 管理桌面助手」或团队工作台「桌面助手」打开同一个配对页。按[安装指南](teamops-device-install.md)一次安装、一次配对，勾选「在本机独立浏览器操作网页」。已有统一设备可以直接保存权限。
2. 等待「本机浏览器已连接」，向个人助手说明网址和目标，核对站点授权及操作范围。需要本人登录时在独立窗口操作，返回工作台继续。执行时可暂停接管。已提交的操作可能无法撤回。
3. 关闭网页操作后不再派发新请求。设备会在下一次唤醒或心跳时停止对应连接。断网或撤权后先核对目标网站，再决定是否重试。换机需先关闭旧设备的网页权限。不能将网站 Cookie 或旧配对文件带到新设备。

## 部署

- 按[内网适配与验收提示词](teamops-unified-desktop-prompt.md)升级。企业站点使用 `BROWSER_EXECUTION_MODE=desktop`。外部只开放工作台 HTTPS、设备接口和同源 WSS 升级入口 `/device/teamops/wake`、`/browser-desktop/socket`。禁止暴露内部端点、池、Worker、远程调试端口或 VNC。旧 server-browser 配置不能用于离线回退。
- 浏览器池使用单实例单进程，多个 Java 实例连接同一个池。在线连接保存在内存，池重启后客户端重新连接，无跨池接续。企业部署的 `BROWSER_DESKTOP_GRANT_URL` 固定为 `http://java-api:8080/internal/desktop/browser`，使用服务间授权，禁止转发到外部。连接、派发及接收消息时重新检查授权。Java 维护同一设备的两类凭据摘要，浏览器子进程只通过匿名管道获得派生凭据。没有第二个开机项或配对文件。网页内容可能按授权范围传给模型，结果、附件、审计记录会返回工作台。
- 旧的独立配对仅供未切换站点使用。统一模式拒绝旧配对码和旧浏览器凭据。切换前请完成旧设备撤销、关闭旧自启并安排资料清理。每次新配对使用独立资料目录。
- Windows x64 轻量版使用员工电脑上的正式版 Google Chrome，完整版固定使用自带的 Chromium。两个安装版都忽略外部浏览器路径设置，各用独立的助手资料目录。轻量版在启动浏览器组件前重新验证 Chrome，卸载或验证失败时浏览器保持离线，请按公司政策修复 Chrome 或覆盖安装完整版。ZIP 版需为用户的登录环境设置 `BROWSER_EXECUTABLE_PATH` 指向受管的真实浏览器程序。浏览器 Agent 需要 `BROWSER_MODEL_BASE_URL`（企业批准的 HTTPS 模型网关）、`BROWSER_MODEL_NAME` 及本人授权。优先用 `BROWSER_MODEL_API_KEY_FILE` 指向受保护的绝对路径，或由凭据管理服务注入 `BROWSER_MODEL_API_KEY`，不要同时使用。不要把服务端的共享模型密钥或 BROWSER_AGENT_TOKEN 发给员工。自启也需能获取配置。内网 CA 按企业策略配置系统信任库和 SSL_CERT_FILE。需要预设站点时只在本机配置审核过的 BROWSER_SITES_JSON。不要降低浏览器沙箱、TLS 和网站授权要求。

## 验收

在隔离 Linux 桌面，构建 JAR、前端与助手 ZIP 后，使用装有浏览器组件依赖的 Python 3.12 执行下列命令。需要 Go 1.26、Java 21、OpenSSL、GIO 和 Chromium。脚本验证真实配对、系统登录项、断连、跨账号拒绝、权限切换、网页点击、登录交接和撤销。在登录阶段取消，不调用企业模型。省略 ZIP 参数仅验证旧版独立配对。

```sh
python3 scripts/package-teamops-device.py --target linux-amd64
python3 scripts/verify-browser-desktop.py --unified-zip artifacts/teamops-device/databuddy-local-agent-linux-amd64.zip
```
