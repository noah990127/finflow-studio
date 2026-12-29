# 用 Web 工作台连接本机 WeLink

## 用户登录后发生什么

**企业内部接入请直接交给内网 Agent 这份[本机 CLI 适配任务书](teamops-welink-cli-intranet.md)。**

登录 Web 只建立网页会话。第一次点击「WeLink 助手」，用户可从工作台下载管理员批准的安装包，也可从公司软件分发渠道取得。跟随[安装与配对步骤](teamops-device-install.md)，在本机和网页核对同一个账号、组织、电脑和指纹。每位用户有自己的设备列表。两台电脑即使重名也各有独立凭据。用户名不能由浏览器在操作参数里指定。

```text
员工浏览器 → HTTPS → Databuddy 服务器 → 指定设备的操作队列
                            ↑
员工电脑的桌面助手 ──────────┘  主动建立 WSS 和 HTTPS
        ↓
同一操作系统账号下的本地适配器 → 本机已登录的 WeLink CLI
```

- 网页在「本机 WeLink CLI」与「转写文件夹」之间显式选择，默认前者。助手依据本机实际配置确定会议来源。两者必须匹配才可登记。若本机还启用了发送功能，配对时同样核验登录身份。使用文件夹读取会议并使用 CLI 发送的组合仍属于文件夹来源。
- 当前浏览器按组织和账号记住最近一次确认配对或明确选择的电脑。只保存设备 ID、公开指纹与会议来源，服务器继续验证每一次请求。新浏览器需要手选执行电脑，即使只有一台在线。网页无法凭登录判断物理位置。手机可以选择本人已配对的办公电脑。设备离线或失效不会切换到别的设备。
- Web 用户点击「获取会议列表」，只请求选中电脑返回指定日期的会议编号、标题、时间和可选的周期编号。浏览器不访问 localhost，不在服务器创建 WeLink 进程。
- 手动导入时，用户选中一场会，选择自己管理的启用项目，确认已获准处理内容后才取该场转写。可单独决定是否允许组织批准的模型整理内容。服务端按原有会议流程生成用户的私人草稿，可继续核对、发布和派发。单凭转写里的名字不能自动派单。周期自动处理可另行授权，企业签名为派单提供已核验的主持人身份与原文证据。
- 仅在本机配置了获准的目标和发送能力后，网页可预览本人输入的消息，确认具体电脑、收件别名和正文后发送。别名对应的真实地址、登录凭据、程序路径和 WeLink 账号校验信息留在本机。收到服务回执仅说明受理情况，不代表已读。
- 没有安装助手的员工仍可用 Web 接收任务、反馈、交付和验收。其他人的电脑无法代为执行设备操作。离线时请求留在原设备队列，用户可以撤销未领取的操作。关闭网页不会停止本机助手。

## 把本机会议绑定到项目

1. 在「项目」里找到你管理的进行中项目，打开「项目连接」。在「我的 WeLink 会议」中点击「从 WeLink 选择会议」。
2. 选择已配对的电脑和会议日期，点击「获取会议列表」。核对项目、会议标题和时间，点击「绑定本次」或「绑定整个周期」。关闭助手后，可在原项目查看本人绑定的会议、范围和电脑。
3. 以后从同一台电脑查询时，助手会显示对应项目。要处理某场会议，点击「导入转写」，核对自动带出的项目，逐场确认导入授权，再点击「生成私密草稿」。绑定本身不会读取转写、自动导入、发布纪要或派单。

**需要每次会后自动处理时**，在 CLI 设备的周期绑定项展开「会后自动处理」，按[用户操作指南](teamops-device-install.md#周期会议只授权一次)启用。规则按工作台登录人、组织、设备、项目、周期、版本隔离。一次授权覆盖此后新开始的会议。单设备最多启用 100 个周期。

**单次绑定优先于周期绑定。** 例如，产品周会已按周期绑定到甲项目，本周专门讨论乙项目。你可以在乙项目选择本周的会议，点击「绑定本次」。导入时，本周的会议会关联乙项目，下周仍沿用甲项目。

- 系统用会议编号和开始时刻识别单场，用来源提供的稳定周期编号 `seriesId` 识别整个周期。不会根据标题或开会频率推断。纯文本、未提供周期编号的 JSON 文件或 CLI 结果只能绑定本次。周期编号的填写方法见[连接器协议](../local-agent/CONNECTOR.md)。
- 要更换同一范围的有效绑定，先在原项目点击「解除绑定」并「确认解除」。解除单场后会恢复匹配的周期设置，解除周期会保留各场的单独设置。已导入的草稿不受影响。
- 原项目停用或你失去管理权限时，助手会隐藏该绑定的项目信息并阻止导入。单次绑定失效时，助手也不会自动改用周期绑定的项目。请在你管理的进行中项目重新选择并绑定本次会议。
- 绑定只在当前组织内对本人选定的设备生效。列表过期后可重新查询，绑定仍保留。换电脑或重新配对后需重新绑定。其他项目连接方式见[项目连接指南](teamops-project-connections.md)。

### 网页接口

以下路径相对于 `/api/teamops/{tenant}/devices`，使用本人网页会话。任务和会议绑定写入以 JSON 提交新的 `requestId` 和布尔值 `confirmed: true`。重试同一次操作沿用原请求编号和内容。

| 请求 | 参数和结果 |
| --- | --- |
| `POST /pairing` | 传 `confirmed: true` 和 `meetingSource: "CLI"` 或 `"EXPORT"`。未指定按 CLI 处理。返回 `code`、`expiresAt` 和 `meetingSource`。生成新的码会使本人在该组织的旧码失效 |
| `POST /{deviceId}/approve` | 核对组织、账号、来源、权限和电脑后传 `confirmed: true` 与 `fingerprint`。配对及设备授权不需要任务请求编号 |
| `GET` 根路径 | 返回 `devices`、`jobs` 和本人可见的 `bindings`。空绑定列表省略。每条绑定包含 `id`、`deviceId`、`projectId`、`unitId`、`scope`、`title`、`heldAt`、`createdAt`。周期绑定显示最初选中的那场会议的标题和时间 |
| `POST /{deviceId}/jobs` 查询 | 传 `kind: "LIST"` 和 `date`（YYYY-MM-DD），返回操作 `id`。从上述 GET 结果找到对应的成功操作，在 `meetings` 中选择会议 |
| `POST /{deviceId}/bindings` | 传 `listJobId`、`meetingId`、`projectId`、`unitId` 和 `scope`。本次用 `OCCURRENCE`，整个周期用 `SERIES`。服务端从这台设备尚未过期的成功列表读取会议及周期编号，返回绑定 `id` |
| `GET /{deviceId}/bindings/{bindingId}/history?page=1` | 仅本人在设备会议授权和项目管理权限有效时可读。近 30 天处理记录每页 10 场，每场只显示最近一次处理结果和本绑定内的尝试次数，按会议开始时间倒序排列。旧记录缺少会议时间时显示处理时间 |
| `POST /{deviceId}/bindings/{bindingId}/automation` | 发送 `requestId`、`confirmed: true`、当前 `version`、`enabled`、`allowModel`、`autoAssign`、`recover`（默认关闭，开启后延长补查至 30 天）和 `days`（1 至 30）、`criteria`（最多 240 字）。自动派单需配置签名公钥。成功后重新读取绑定的 `automation` 版本和最近状态 |
| `POST /{deviceId}/bindings/{bindingId}/remove` | 只需请求编号和确认字段，成功返回 `{"ok":true}` |
| `POST /{deviceId}/jobs` 导入 | 传 `kind: "IMPORT"`、`listJobId`、`meetingId`、`projectId`、`unitId`、`consent: true` 和 `allowModel`。已绑定时还须传当前生效的 `bindingId`，项目与部门必须匹配。返回操作 `id` |

绑定和导入时，`listJobId` 取自列表操作的 `id`，`meetingId` 取自所选会议行的 `id`。写入后刷新面板。列表行的 `bindingId` 指向本场生效的绑定，`seriesBindingId` 指向可用的周期绑定，两者可能不同。缺少绑定时对应字段省略。`bindingUnavailable: true` 表示当前绑定不可用。导入时若绑定或权限已变化，请刷新列表并重新核对。服务端不会更改已排队请求的目标项目。

## 本人授权的登录自启

Windows 双击 `Start.cmd`，macOS 或 Linux 运行 `./local-agent start`。核对组织、账号、设备指纹和权限后，本人在电脑输入 `YES`，并在网页确认配对，顺序不限。两项确认都完成后才写入启动项并立即在后台运行。旧版有效配对可退出旧进程，打开一次新版并选择 `YES`。输入 `ONCE` 或手动执行 `run` 只在前台运行，按 Ctrl+C 停止。

后台程序仅在当前用户登录系统桌面时自动启动，无需管理员权限。无人登录时不运行，不安装系统服务，也不在意外退出后反复拉起。系统策略和个人登录项开关仍然有效。

| 系统 | 本人登录启动项 | 安装的程序副本 |
| --- | --- | --- |
| Windows | `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` 的 `Databuddy Assistant` 值 | `%LOCALAPPDATA%\Databuddy\Assistant\Databuddy-Assistant.exe` |
| macOS | `~/Library/LaunchAgents/com.databuddy.local-agent.plist` | `~/Library/Application Support/Databuddy/local-agent/bin/databuddy-assistant` |
| Linux 桌面 | `~/.config/autostart/com.databuddy.local-agent.desktop` | `~/.config/Databuddy/local-agent/bin/databuddy-assistant` |

Linux 需支持 XDG 自动启动，若设置了 `XDG_CONFIG_HOME`，两处 `~/.config` 都用该目录替换。启动项只指向已安装的程序副本并传入 `background`，不含配对码或设备密钥。

用 `Settings.cmd` 或 `./local-agent settings` 查看状态。暂停保留启动项，可手动恢复或等到下次登录。关闭自启会停止后台助手并移除启动项，保留配对。停用时先在网页撤销，再在本机清除配对，详见[命令说明](../local-agent/README.md)。若系统中有同名但内容不同的启动项，助手不会覆盖或删除，请交由 IT 核对。

## 服务器只需要 Databuddy

1. **先升级服务端，再发布新的助手安装包。** 部署分支为 `codex/teamops`。备份数据库，同步更新 Java、前端和 Nginx。初始化清单中的 `team-devices.sql` 初始化设备、队列与会议绑定表，并为 `team_device_code`、`team_device` 添加 `meeting_source` 字段。升级前的配对码需重新生成，旧版未确认的登记请拒绝后重新配对。旧的有效授权标为 `UNKNOWN`，不推断为 CLI，仍可显式选择使用。更换来源或要重新验证 CLI 时，请先处理队列再撤销设备并重新配对，原会议绑定需要重建。自行管理迁移时在现有 TeamOps 表后执行这份 SQL。可设置 `FINFLOW_TEAMOPS_DEVICES_ENABLED=false` 暂停设备通道，原有组织、会议和任务保持可用。默认允许已登录成员自愿配对。关闭开关不会删除授权或数据。回退前先清理在途操作、核对发件结果并撤销设备。
2. 生产入口使用公司信任的 HTTPS。代理保留 `Host`，在受控边界重设 `X-Forwarded-Proto` 为 `https`，转发 `Authorization`。前端及内网 Nginx 需转发 `/device/teamops/` 下的 `POST` 接口 `pair`、`status`、`claim`、`receipt`、`series`、`series/ready`、`series/checked`，并为 `wake` 支持 WebSocket Upgrade。网关应限制请求大小，回执上限 512 KiB，允许回执请求处理 370 秒，禁止记录报文、设备凭据和查询串。只开放规定的设备路径，继续隔离 `/internal/teamops/`。网关配置正常的请求频率限制，避免按共享 NAT 地址粗暴封禁。
3. 用户操作系统必须能访问工作台 HTTPS 地址，电脑无需开放入站端口。WSS 只传固定的 `wake` 提示，不携带正文、命令或密钥。助手持自己的设备凭据领取请求，多副本部署时未命中持有连接的实例或 WSS 故障可由约 15 秒一次的 HTTPS 轮询补偿。
4. 不配置通用任务 CLI 连接器，不需要在服务端部署任何 WeLink 客户端、企业账号、用户桌面、共享 WeLink 登录池或群监听服务。桌面助手没有执行任意远程命令、浏览本机目录或采集私聊的操作。

### 如何判断设备是否在线

- `POST /device/teamops/series` 仅接收空对象。已授权的 CLI 设备取得周期摘要、版本、生效时间和待查日期。桌面助手在本地筛选，约每 3 分钟在空闲时检查。旧助手仍使用三日窗口。新版请求头带 `X-Databuddy-Series: 2`，取得一次性 `scanId`。状态中 `lastCheckAt` 表示领取计划，`checkedAt` 表示完成本轮检查，`checkFailedAt` 表示最近一次未恢复的失败。用户另行勾选延长补查后，每轮最多额外查询一个日期。第四个日期仅匹配 `historyBindings` 中获授权的周期，按日期递进至前三天，每天重新补查迟到的转写。超出三日的会议仅生成私人草稿。
- `POST /device/teamops/series/checked` 只发送本次 `scanId` 和布尔值 `success`。助手查完列表并报告就绪场次才确认。失败、换设备、重放、重新授权、超过 15 分钟或领取新计划后，旧回执不能推进补查。没有回执的场次在下一轮重查。这个接口不上传会议清单、转写或错误详情。成功检查和后续 IMPORT 导入结果分别展示。
- 在周期绑定的「会后自动处理」展开「近 30 天处理记录」，查看单场结果、打开对应纪要。结果中的 `pending` 是导入完成时未关联任务的建议条数，后续人工处理进度请打开纪要核实。主持人转述旧指令、存在撤回或无法核实发言时保留人工核对。记录只含工作台纪要编号、时间、状态和数量，不返回正文、外部会议编号或签名。旧版应用升级需应用最新 `team-devices.sql`，原记录没有的建议数量和原因不会推测补齐。
- `POST /device/teamops/series/ready` 只上报选中的就绪场次元数据。后端再次检查归属、授权、时间、单次例外及重复，再排入原有 IMPORT 队列。领取、回执和写入前校验有效版本。取消过的自动导入不会因下次扫描而重建，同一用户跨设备去重。失败或过期可在补查范围内重试，含首次最多入队三次，间隔至少 3 分钟。人工处理仍可用。
- `POST /device/teamops/status` 携带设备凭据和 `{}` 检查授权，不领取工作或刷新心跳。开启自启需要返回 `ACTIVE`。`PENDING` 时等待网页确认。
- `POST /device/teamops/claim` 领取任务并更新心跳。后台助手提交 `{"mode":"LOGIN"}`，前台和旧版助手提交 `{}`。网页从在线设备的 `runtimeMode` 显示「登录自启」或「手动启动」（`LOGIN` 或 `MANUAL`）。该字段仅反映连接方式，无法证明系统允许下次登录自启。
- 正常停止时助手尝试向 `status` 提交 `{"mode":"STOPPED"}`，清除在线标志。断网、睡眠或异常退出导致心跳中断时，最后一次领取满 60 秒后显示离线，网页不再展示运行方式。耗时较长的 CLI 或模型操作也可能造成短暂离线。

### 让用户在工作台直接下载

可选。IT 在构建机完成[打包与签名](teamops-device-install.md)，核对平台，按最终 ZIP 字节更新 `SHA256SUMS`。将获批目录放到受控、只读且容器服务账号可读的位置。每个 ZIP 最多 16 MiB。每行格式是小写的 64 位十六进制 SHA-256、两个空格和固定文件名。管理员从可信渠道取得清单本身的 SHA-256。

```sh
python3 scripts/package-teamops-device.py --version pilot-1
sha256sum artifacts/teamops-device/SHA256SUMS
# 在部署环境填入批准目录和清单摘要后，叠加以下文件
docker compose -f docker-compose.internal.yml -f docker-compose.devices.yml config --quiet
docker compose -f docker-compose.internal.yml -f docker-compose.devices.yml up -d
```

`FINFLOW_TEAMOPS_DEVICE_PACKAGE_PATH` 指向服务器上的已批准 ZIP 目录。使用 Compose 时填绝对宿主路径。`FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256` 填清单摘要。Java 启动时校验并缓存准确的 ZIP 字节。清单、文件或摘要不匹配时中止启动。更新需同步替换目录和可信摘要，再重新部署。下载需登录并属于当前组织。两项都不配置时，网页显示公司分发指引。工作台不会自动安装、更新或执行 ZIP 内的程序。

## 会后自动处理部署

同步更新前后端、代理、`team-devices.sql` 及个人桌面助手。原绑定默认关闭。自动纪要不需要签名密钥。自动派单需公司受信服务核验发言，并设置 `FINFLOW_TEAMOPS_SERIES_PUBLIC_KEY`。详见[内网实施和签名协议](teamops-welink-cli-intranet.md#周期会议会后自动处理)。配置错误或撤掉公钥时，新派单停止，原有纪要授权仍可工作。

## 公司 CLI 接入

桌面助手自带 TXT 和 JSON 导出目录读取模式。公司提供本机 CLI 时，IT 按[连接器协议](../local-agent/CONNECTOR.md)在**每位员工的电脑**安装受管适配器并提供个人配置。可预置到用户配置目录中的 `Databuddy/local-agent/welink-cli.json`。首次启动显示账号、能力及目标别名。私有命令、参数和身份字段需以公司 CLI 的实际版本核定。网页下发的业务数据通过标准输入传给固定程序，不能拼进 shell 或切换可执行文件。

先读取本机真实登录账号并和本地配置核对。请求执行时适配器还需绑定已核验的实际会话，返回当前账号供二次比对。切换 WeLink 账号、退出或无法核对时停止处理。若公司不允许安装本地程序，应继续用授权导出文件和原有网页手动上传。多员工共用一台电脑时必须使用各自操作系统账号、独立配置和各自 WeLink 登录态。一个本地状态目录只保存一份配对，不能复制到其他设备。

## 授权与故障语义

| 事项 | 行为 |
| --- | --- |
| 设备配对 | 每组织每人最多五台有效或待确认设备。一次码和指纹确认分别限时五分钟。设备生成随机密钥，服务端只保存摘要。网页不能读取密钥。授权有效期 90 天，成员版本或账号会话版本变化后失效。设备授权独立于浏览器退出登录，停用时应在网页撤销 |
| 工作请求 | 确认后按请求编号去重，指定设备串行领取。重复提交同一请求不重复执行。列表和转写读取租约 180 秒，失联最多尝试三次。模型处理期间延长保存期限。服务端在领取、接收结果和写入草稿时重新核对权限。项目版本改变时重新发起 |
| 会议列表 | 查询与结果有效期合计 20 分钟，仅本人可见。最多 100 场。不保存未选择会议的正文。导入排队最多 30 分钟，最多 60,000 个 UTF-16 代码单元。同一组织同一用户按会议编号和开始时间跨设备去重。不同人员的私人草稿相互独立，建议每场会议指定一位导入负责人 |
| 会议绑定 | 绑定表保存来源编号摘要、所选会议的标题与时间、绑定范围、设备和项目关联及创建时间。解除绑定时删除对应条目。设备授权撤销或失效后，服务端会清理该设备的绑定 |
| 发送 | 仅本人明确核对后入队，最长排队 10 分钟。排队时数据库暂存正文，领取后清除。目标限本机登记的别名，最多 20 项。已开始的发送不会被服务器重新分配或自动补发。未知结果显示「结果待核对」，请在本人 WeLink 确认。撤销无法撤回设备已经收到的资料或已发出的消息 |
| 数据留存 | 设备与操作编号、审批和撤销保留审计记录，不写入转写或消息正文。成功导入保留去重摘要和会议引用。其余设备操作记录通常保留 30 天。私密草稿中的原文随会议独立保存，解绑不删除草稿。生产须保护数据库、备份、本机导出和操作系统账户 |
| 断网 | 同一台设备恢复后继续领取。回执重复提交校验租约与摘要。本机持久化待确认发送标记和回执，无需保存消息正文。设备在实际投递后崩溃时先核对结果。过期或失去授权的回执无法修改数据 |

## 验收

```sh
(cd backend-java && mvn -Dtest='TeamDevice*Test,TeamMeetingTest,TeamMeetingReviewTest,TeamTranscriptionTest,EnterpriseChatTest' package)
(cd frontend && npm ci && node --test tests/*.test.mjs && npx vue-tsc --noEmit -p tsconfig.app.json && npm run build)
(cd local-agent && go mod verify && go test ./... && go vet ./... && go build .)
python3 scripts/package-teamops-device.py
python3 -B scripts/verify-teamops-device.py --agent local-agent/local-agent --packages artifacts/teamops-device
# Linux 桌面验收需要 gio 和 /proc 文件系统
python3 -B scripts/verify-teamops-autostart.py --agent local-agent/local-agent
```

浏览器验收需要 Java 21、Go 1.26+、Python 3.11+、OpenSSL、Playwright 和 Chromium。脚本在临时 HTTPS 环境启动两个独立的 Go 进程，配对不同 Web 账号下同名的电脑，用各自的授权导出文件验证隔离、设备唤醒、选取会议、私密草稿、重复请求、取消与撤权。可用 `--java` 和 `--chromium` 指定可执行文件。这项验证不依赖真实企业账号。生产试点需用获准的本机 CLI 另测登录切换、权限拒绝、客户端升级、真实回执、防重和目标机系统策略。

登录自启脚本用临时用户目录和 GIO 加载实际的 XDG 启动项，模拟注销与再次登录，验证双重确认、单进程、设置菜单、暂停恢复、关闭自启、保留配对升级和撤权。关闭首次浏览器会话并重新登录后，直接查询第二天的新会议。真机重启及各系统的安全策略需要另外验收。

### 真机重启验收清单

对每种拟发布的系统和处理器组合，使用最终 ZIP、独立测试账号和虚构转写。记录系统版本、包版本和各项结果，勿记录配对码、设备凭据或真实会议内容。

1. 首次配对时先在本机输入 `YES`，网页暂不确认。检查系统中没有新增启动项或后台进程。确认网页指纹后等助手提示成功，关闭启动窗口，验证仅一个后台进程、网页显示在线且可查询测试会议。
2. **重启电脑**，停在系统登录界面。从另一台获准设备观察工作台，超过一分钟后应离线。登录原系统账号，不打开启动程序，不运行 `start`。待联网后确认无终端弹出，仍是同一设备指纹，只有一个后台进程，网页显示「登录自启」。新增不同日期的测试文件并查询新标题，排除旧结果。
3. 在设置中暂停，确认助手停止，启动项仍在。恢复后再暂停并注销，重新登录应自动恢复。关闭自启后重启并登录，确认无启动项、进程或心跳，配对仍有效。使用 `ONCE` 验证「手动启动」，按 Ctrl+C 停止后不应再自动启动。
4. 重新开启登录自启，无需重新配对。在网页撤销测试设备，确认助手联网收到失效响应后停止并移除启动项。在本机清除配对，检查已安装的程序副本和凭据已删除，导出文件仍在。

### 登录自启、配对和导入验收记录

- Linux 上运行 Java 21、生产 Vue 构建、Chromium 和从 ZIP 解压出的两个独立助手。两个员工的电脑同名，导出目录互不相同。浏览器真实走 HTTPS 与 WSS，验证了安装包访问控制和六份 SHA-256、一次性配对、离线取消、本人确认、列出 TXT 和 JSON 元数据、单独导入、重复回执、草稿可见范围、撤权及另一台设备继续工作。测试输入为临时会议文字。
- 前端 247 项测试、类型检查和构建通过。H2 上与设备、会议、转写、聊天授权有关的 37 项测试通过。PostgreSQL 17 单独复验设备与 WSS 的 13 项通过。不同数据库重复覆盖部分行为。
- 临时 Linux 用户目录下用 GIO 启动实际 XDG 登录项，移动原下载文件后，在新浏览器手动选定电脑即可查询会议，无需重新配对。通过两套 Nginx 配置验证 HTTPS 授权、自启连接、停止、WSS 唤醒和撤权，未在代理及服务端测试日志中检出配对码或凭据。
- Go 模块校验、静态检查和竞态测试通过。Windows、Linux 和 macOS 均构建了 x64、ARM64 两种安装包并验证摘要。Windows 和 macOS 尚未在原生环境运行。外部消息未发送，真实 WeLink 账号切换、命令和回执仍需内网联调。
