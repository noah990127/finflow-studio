# 第四轮工作台验收 · 同一份 Office 原件与关页后的桌面提醒

分支为 `codex/teamops`，从 `8911677` 增量升级，第四轮功能提交为 `9746daad10c3b8723c272a924b07df967687493c`。请拉取同时包含本页及功能提交的版本。员工可先读[快速上手](workbench-quickstart.md)。内网 Agent 按[升级与修复任务书](teamops-workbench-agent.md)取版、保留适配并逐项复测[32 项场景](teamops-workbench-readiness.md)。本页记录功能范围、复测方法与本地证据，不能据此放行真实业务。

## 一份文件从个人工作台交给同事

1. 从个人文件或交付件打开最新版本的 **DOCX、XLSX 或 PPTX**。先保存并退出单人编辑。点 **协同编辑**，选双方所属的组织与项目，按工号核对同事。历史版、只读分享、CSV、PDF 和旧版二进制格式不能从这里发起共编。
2. 勾选完整原件授权，点 **确认邀请并进入编辑**。一次可选 1 至 20 名仍有效的项目成员，8 小时内有效，人数另受文档服务许可与实际并发限制。对方可以查看、修改和下载整份文件，包括隐藏工作表、批注和文档属性。只希望核对一段文字时使用[画布选段评审](assistant-canvas.md)。邀请不开放个人项目、原对话和原件的私人版本历史。
3. 同事进入个人工作台，打开「我的待办」或「团队待办」中的 **协同编辑**。共用一份实时文档，分别显示参与者身份。两人可同时编辑，不需要下载后重新上传。提交给 WeTask、发送邮件或发起审批仍按原流程核对。共编不会自动修改已经发出的附件。
4. 按 Ctrl+S 或点 **保存到工作台**，等待工作台收到版本，下载核对后再交付。「已请求保存」只表示请求已发出。最后一人退出时仍可能有回调在途。可在授权期内重新进入，退出该窗口不撤销邀请。
5. 确认所有人都保存并退出后，发起人点 **结束协同** 并确认。邀请、读取和回写权限随即失效。任一参与人失去项目成员资格、组织或账号失效、原件不再可用、授权到期时，整场失效。如需更换成员，重新核对最新版本再发起。已保存版本保留，未同步修改可能丢失。系统无法收回已经下载、截图或缓存的内容。

**出现异常时**，先停止继续改动，尽可能在编辑器内另存本人有权保留的副本，核对原件最后收到的版本。若原件被另一个流程更新，工作台拒绝覆盖，不自动合并两份文件。发起人结束冲突会话后再选择新版。网络故障时工作台会拒绝过期或已撤销的回写，并重试断开文档服务会话。断开并非对离线屏幕的远程擦除。

## 离开网页后继续工作

- 在个人或团队工作台打开「桌面助手」，选择已配对电脑，点 **开启桌面提醒 → 发送测试提醒**。授权按设备隔离，默认关闭。只收提醒无需授权会议、邮件或浏览器操作。已授权的电脑登录后需保持新版标准助手运行，关闭整个浏览器也可接收。网页提醒是独立开关。
- 桌面只显示通用提示，覆盖个人起草、AI 成员结果、画布评审、有效共编邀请和本人团队通知。设备恢复连接后补查授权后最近 7 天内仍有效的事项。系统接收提醒不会标记业务已读、批准或提交。Windows 和支持通知操作的 Linux 可点击返回工作台，macOS 需手动打开。系统策略、专注模式和权限会影响实际显示。详见[使用、排障与三端验收](teamops-desktop-notifications.md)。
- 加入团队后，即使待办数是零，仍可从个人待办管理按项目自动准备的授权。升级后从任务新建的个人草稿保留返回原任务的关联，换设备登录后可继续核对。服务端按本人、个人项目、会话和任务权限重新检查。未发送文本不跟随关联上传，升级前仅在浏览器暂存的旧关联不批量迁移。

## 站点迁移和回退

1. 保留工号 SSO、员工电脑的 WeLink CLI、WeTask MCP、模型和设备配对。暂停新增写入，核对旧任务、审批、回执、文件版本与在途编辑。完成旧会话保存后，备份数据库、对象存储和站点配置。先在隔离副本恢复，所有实例必须能读到同一份文件。
2. 先用一个 Java 实例迁移，再启其他新版实例。核对 `schema.sql` 的 `office_live`、`office_live_member`、`office_live_receipt`，`team-tasks.sql` 的 `team_task_draft_link`，`team-devices.sql` 的 `team_desktop_notice`、`team_desktop_delivery`、`team_desktop_notice_item` 及 `assistant_crew_run.notice_ready_at`、`assistant_canvas_review.answered_at`。不要为旧数据补造事件时间。重启检查幂等。不要混跑不同版本的消费者。
3. 站点内使用获准的 ONLYOFFICE Docs。内网 Compose 参考下表。Java 与文档服务共用独立随机的 `ONLYOFFICE_JWT_SECRET`，由密钥管理服务注入，至少 32 字符，须与登录密钥分开。不要把值写入仓库或日志。旧的短默认密钥无法启用共编。新装本地开发容器由 `scripts/start-local.sh` 生成本地密钥，已有容器不会自动换密钥。变更时先排空旧会话，再同步更新两端。

| 配置 | 内网 Compose 对应值 | 核对内容 |
| --- | --- | --- |
| `FINFLOW_OFFICE_ENABLED` | `true` | 后端启用编辑器。核实企业许可、连接并发和引擎补丁版本 |
| `FINFLOW_OFFICE_DOCUMENT_SERVER_URL` | `/office` | 浏览器经同源 HTTPS 访问编辑器，加载脚本和 WebSocket |
| `FINFLOW_OFFICE_INTERNAL_URL` | `http://onlyoffice-documentserver` | Java 只从受控文档服务读取已签名回调中的缓存文件，发送保存与断开请求 |
| `FINFLOW_OFFICE_API_BASE_URL` | `http://java-api:8080` | 文档服务须能回连 Java，容器内 localhost 指容器本身 |
| `FINFLOW_OFFICE_JWT_SECRET`、`JWT_SECRET` | 同一份站点 Office 密钥 | 启用 JWT，保留 `JWT_HEADER=AuthorizationJwt`。所有副本时间同步 |
| `FINFLOW_OFFICE_MAX_EDITOR_FILE_BYTES` | `314572800` | 按网关、引擎、Java 堆内存及业务需要确定更低上限，不能据此承诺 300 MiB 并发编辑 |

4. 更新网关和 Web。参考 `deploy/internal/nginx.conf`，保留 WebSocket、签名头，文档服务不接收应用 Cookie。文件票据和编辑器请求不得记录完整 URL、请求体或查询串。只给文档服务必要的内部网络路径，禁止访问元数据服务。共编读取和回调使用限定用途、文档及会话代次的票据，写入还要校验文档服务对状态、文档键和保存地址的签名。其他 API 继续验证员工登录。禁止整段放开 `/api/office/`。
5. 保留设备 HTTPS 认证，仅增加 `POST /device/teamops/notifications/poll` 与 `POST /device/teamops/notifications/receipt`。按[企业发行](enterprise-desktop-release.md)构建并签名新的标准助手，先灰度验证[自动更新](teamops-desktop-update.md)，再推广。单独更新 Web 和 Java 无法让旧助手显示系统通知。
6. 发现错误回写、越权或重复外发，暂停消费，保全版本及回执，关闭测试设备提醒并结束测试共编。确认兼容后回退应用与网关，保留增量表和文件。若必须恢复数据，先在副本对账备份后的每次业务写入。不得重放邮件、工单和附件提交。

## 隔离验收步骤

在测试机使用 Java 21、Maven、项目要求的 Node、Python 3.12 与 Playwright、python-docx、openpyxl、python-pptx、Chromium。PostgreSQL 需 `initdb`、`pg_ctl`，使用普通用户。桌面验证另按[Linux 实机脚本](teamops-desktop-notifications.md)准备本机环境。

```sh
set -eu
python3 -I scripts/check_welink_boundary.py
(cd frontend && node --test tests/*.test.mjs && npm run build)
(cd backend-java && mvn -B -ntp -Dtest=OfficeCollaborationTest,OfficeSessionServiceTest,DesktopNotificationsTest,TeamInboxTest,TeamDevicesTest,TeamDeviceSocketTest,AssistantCanvasTest,TeamCrewLeaseTest,TeamAgentCrewRunTest package)
python3 -B scripts/verify-teamops-postgres.py --native
STUDIO_TEST_PYTHON="$(command -v python3)" python3 -B scripts/verify-teamops-postgres.py --workbench
python3 -B scripts/verify-workbench-quickstart.py --chromium "$(command -v chromium)"
```

上面的工作台集成测试需让指定 Python 可导入 httpx。实际模型用例需设置已启动的隔离 Worker 和模型端口 `FINFLOW_CREW_TEST_WORKER_PORT` 与 `FINFLOW_CREW_TEST_MODEL_PORT`，见[模型复测说明](teamops-workbench-round3.md)。检查测试报告里的跳过项，未执行的检查单列。

使用专用隔离测试机和获准的测试镜像。下例只在回环地址发布测试编辑器。临时密钥只给这一个测试容器，不能使用站点密钥。仓库脚本分别启动临时 Java、H2、两个浏览器上下文和本地前端。文档服务与 Java 同机且共享回环地址时可省去容器回连程序。不要把测试转发程序部署到业务环境。

```sh
set -eu
umask 077
qa=$(mktemp -d)
python3 -c 'import secrets; print(secrets.token_urlsafe(48))' > "$qa/office.key"
cid=$(JWT_SECRET="$(cat "$qa/office.key")" docker run -d --rm --name studio-office-qa \
  --label studio.office.qa=true -p 127.0.0.1:18982:80 \
  -e JWT_ENABLED=true -e JWT_SECRET -e JWT_HEADER=AuthorizationJwt \
  -e ALLOW_PRIVATE_IP_ADDRESS=true -e ALLOW_META_IP_ADDRESS=false onlyoffice/documentserver:8.3.3)
trap 'docker stop "$cid" >/dev/null || true; rm -f "$qa/office.key"; rmdir "$qa"' EXIT
curl -fsS --retry 60 --retry-all-errors --retry-delay 3 http://127.0.0.1:18982/healthcheck
python3 -B scripts/verify-office-loopback.py &
relay=$!
sleep 2
kill -0 "$relay"
for script in verify-office-collaboration verify-office-formats
do
  python3 -B "scripts/$script.py" --jwt-file "$qa/office.key" --chromium "$(command -v chromium)"
done
```

测试回连程序只接收临时容器内回环地址上的带票据原件预览、共编内容与保存请求，限 4 MiB 测试数据。DOCX 走工作台完整 UI。XLSX、PPTX 使用同一套登录、授权、会话及保存接口，直接驱动官方编辑器。内网还须走实际站点网关，对三种文件和交付件分别核对两人工号、同屏更新、版本下载、拒绝第三人、断线恢复、冲突和撤权。

## 本轮实测结果

按 32 项清单核对范围，针对变更涉及的链路跑以下回归。使用合成业务资料及临时账号，调用真实软件。不同测试批次有重合，不能相加作为独立用例数。

| 硬性验收条件 | 本地证据 |
| --- | --- |
| 同一资源保留两人修改与初始版本 | 真实 ONLYOFFICE Docs 8.3.3 和两个 Chromium 登录上下文。DOCX 从只读预览、工号选择、个人待办到 Ctrl+S 和工作台保存，下载读取两人文字。XLSX 两人分别填入 A4、A5，原 B2 数值仍在。PPTX 各加一张幻灯片，最后有三张且首页标题保留。三份初版字节均不变 |
| 分享边界、保存冲突与异常安全 | 受邀人不能读取私人历史，结束后远端编辑器退出，旧邀请和重进入口失效。数据库测试另覆盖过期、失权、签名校验、重复回调、独立写入、文件截断和预览服务离线。修正测试网络漏转发只读预览的问题，重跑完整 DOCX 用例通过 |
| 完全退出浏览器后仍有提醒 | Linux 标准助手 ZIP、回环 TLS、独立 Xvfb、真实 D-Bus 与 Dunst。实测显式开启、测试回执、另一工号拒绝、点击目标、关闭浏览器、暂停助手后派单、恢复补发、通知历史脱敏、重启去重、未读保留和关闭。Windows、macOS、Linux amd64 交叉构建，Go 模块验证、单测和定向竞态检查通过 |
| 个人与团队衔接且保留人工判断 | 真实 Chromium 首次使用脚本通过。未入组与已入组零待办分开验证，360px 认领、准备草稿、全新浏览器重新登录返回任务且未发送正文没有迁移。真实回环 Worker 及 Qwen2.5-1.5B-Instruct 验证自动准备一份私人 Word、审核后才提交，未触发真实企业派单 |
| 构建与回归可复核 | 前端 458 项通过，类型检查、Vite 生产构建、两个 Nginx 配置检查、Compose 解析、WeLink 边界检查通过。H2 第一批 88 项通过，补预览故障保护后 Office 回归 10 项通过。PostgreSQL 工作台 178 项中首次 177 项通过、1 项因未指定 Python 跳过，指定 Worker Python 后单独补跑真实 stdio 到 Java 网关测试通过。最终 PostgreSQL 原件、桌面、待办专项 20 项通过 |

### 仍须分开验收

- 使用真实工号 SSO、公司策略、WeLink 的员工本机 CLI、WeTask MCP、邮件、内网对象存储和文档网关，逐条核对[内网任务书](teamops-workbench-agent.md)。私有路径与批准范围不得被公共代码覆盖。
- Linux 通知已实测。Windows、macOS 的交叉构建不能证明受管设备一定显示通知。须实测企业签名、安装、后台升级、断线、锁屏与专注模式。用户退出系统或关闭助手时只能等待恢复，操作系统接收不等于员工已看到。
- 本轮没有重测千人生产混合负载、千人同时编辑、特定 Office 字体与嵌入对象的保真度，也未给真实员工易用性打分。团队人数、活跃编辑连接数和同时推理数须分别容量规划。按许可与生产等价数据核实编辑并发、文件尺寸、内存和回调延迟。旧版[专项报告](teamops-workbench-round2.md)仅作对照。
