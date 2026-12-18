# 员工电脑上的个人浏览器

个人工作台的网页 Agent 和结构化浏览器操作，默认在已配对员工电脑的独立 Chromium 窗口执行。网页仍显示任务进度、人工待办和审批。登录、扫码、短信及人工接管都在电脑的真实窗口里完成。不会接管员工平时打开的标签页。浏览器资料和 WeLink 授权分开，两个助手各配对一次。

## 员工使用

1. IT 部署后，Windows 双击 Start.cmd，Linux 或 macOS 运行 `sh Start.sh`。首次选择是否随本人登录启动，看到 16 位配对码后，打开个人工作台的「网站授权与审计 → 浏览器 → 本机浏览器」。
2. 输入配对码，在电脑上核对工作台地址和本人账号，再输入 YES。码在三分钟内有效。只核对本人发起的请求。每个账号同时绑定一台浏览器电脑，授权有效期 30 天。未配对、电脑休眠或掉线时不能在其他机器继续执行。
3. 在个人助手里指定网址及工作目标，核对网站、内容以及授权范围。登录提示出现后在独立窗口操作，返回工作台继续。执行中点「暂停并接管」，等到人工待办出现再操作。已开始的步骤可能先完成。审批提示仍需单独确认。
4. 换电脑时先核对未完成任务，在网页解除绑定，停止旧助手并执行 `desktop_start.py forget`。这会取消自启并删除本机配对文件。旧浏览器资料按公司策略单独清理，新配对不会复用旧资料。网络中断或撤权后先核对目标网站上的实际结果，不要直接重发。

## 给内网 Agent 的升级任务

只升级经批准的 codex/teamops 版本，在独立工作树保留私有配置、站点卷、SSO 和现有 WeLink 配对。不要推送。先结束或核对旧的服务端浏览器任务，保留只读历史。旧浏览器的登录资料、窗口和未完成任务不会自动迁移到员工电脑。

- 同步构建 Java、Vue、browser-pool 和内部 Nginx。核对实际使用的 Nginx 配置包含 `/browser-desktop/socket` 的 WSS 升级规则。外层网关使用企业 TLS，禁止记录握手内容。只开放网页及此 WSS 入口，不对外开放浏览器池、调试端口、VNC 或 Worker。设备主动连接，账号由 Java 登录会话提供，浏览器网页不能直接建立助手连接。
- 企业站点保持 `BROWSER_EXECUTION_MODE=desktop`，执行 `python3 -I scripts/check_welink_boundary.py` 和 `python3 scripts/studio_site.py check --site "$SITE"`。旧的容器浏览器处于独立的 server-browser 配置中，禁止在企业站点启用。已运行的旧容器需在核实无在途任务后由运维停止。不要直接删除旧卷。
- 浏览器池承担连接路由，使用一个实例、一个 Uvicorn 进程及持久化的 browser-pool-data 卷。多个 Java 实例连接同一个池。配对记录只保留账号、密钥摘要及有效期。池重启时连接会中断，在线客户端自动重连。当前未实现多活网关或跨网关接续。业务数据仍通过 Studio 流转，页面内容可能按任务范围传给批准的模型，结果、附件、审计等可能回到服务器。
- 员工电脑需要受管的 Python 3.12 环境、Chrome/Chromium、内网证书以及用户级目录。只在受控构建环境产生客户端包，审核依赖、生成锁文件、签名并通过企业渠道发放。此命令生成源码运行包，不含 Python、Chromium、个人密钥或公司私有配置。

```sh
python3 scripts/package-desktop-browser.py browser-desktop.zip --studio "$STUDIO_ORIGIN"
```

在电脑的固定安装目录解压。按操作系统在该目录创建虚拟环境。使用获准的内网依赖源或经验证的离线 wheel 目录。下例中的 wheel 目录由企业提供。

```sh
python3.12 -m venv .venv
.venv/bin/python -m pip install --no-index --find-links "$WHEELS" -r desktop-browser-requirements.txt
sh Start.sh
```

```powershell
py -3.12 -m venv .venv
.\.venv\Scripts\python.exe -m pip install --no-index --find-links $env:WHEELS -r desktop-browser-requirements.txt
.\Start.cmd
```

- 为用户的登录环境设置 `BROWSER_EXECUTABLE_PATH` 指向受管的真实浏览器程序。浏览器 Agent 需要 `BROWSER_MODEL_BASE_URL`（企业批准的 HTTPS 模型网关）、`BROWSER_MODEL_NAME` 及本人授权。优先用 `BROWSER_MODEL_API_KEY_FILE` 指向受保护的绝对路径，或由凭据管理服务注入 `BROWSER_MODEL_API_KEY`，不要同时使用。不要把服务端的共享模型密钥或 BROWSER_AGENT_TOKEN 发给员工。自启也需能获取配置。内网 CA 按企业策略配置系统信任库和 SSL_CERT_FILE。需要预设站点时只在本机配置审核过的 BROWSER_SITES_JSON。不要降低浏览器沙箱、TLS 和网站授权要求。
- 可在配对后用上述虚拟环境的 Python 执行 `-I desktop_start.py enable` 或 `disable` 管理登录自启。Windows 使用 HKCU Run，macOS 使用用户 LaunchAgent，Linux 使用 XDG autostart。每次只启动一个实例。禁止作为系统服务或放在服务器上运行。
- 与 WeLink 设备队列互相独立，不互相授予浏览器或会议权限。此改动覆盖个人网页操作，服务器文档渲染、网页检索、独立手动录制和旧的专项工具不属于这个执行通道。

## 验收

构建 JAR 和前端后，在隔离 Linux 图形会话用上述依赖运行 `python scripts/verify-browser-desktop.py`。该脚本使用临时证书、数据库和隔离电脑目录，验证真实网页配对、进程重启、浏览器点击、登录交接、跨账号拒绝及撤销。它在登录阶段取消，不调用企业模型。

在公司电脑用真实员工 A、B 分别配对。请 A 通过自然语言打开获准测试站点并完成查询、暂停接管、继续及一次明确批准的表单操作。对照目标网站、电脑进程和返回结果。核对 B 无权操作 A 的电脑。关闭浏览器助手、撤权、重新登录系统、模拟网络中断后核实不会发到服务器，也不重复提交。报告检查的 SHA、平台、过程和脱敏证据，不返回凭据、配对码、页面截图或业务正文。
