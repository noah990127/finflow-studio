# Databuddy 内网实施任务书 · 用户电脑上的 WeLink CLI

适用仓库 `noah990127/finflow-studio`，分支 `codex/teamops`。这份文件可以直接交给公司内网的代码 Agent。涉及厂商的实际命令、权限及返回字段，必须以获准的本机版本和企业文档为准。

## 给内网 Agent 的任务

请在内网代码副本上接通用户本人电脑的 WeLink CLI。先只读验证身份、按日期查询会议、按实例导入本人有权使用的转写。用两个独立测试账号完成隔离、改号、离线、撤权及周期会议验证，提交代码、适配说明、版本矩阵和脱敏验收记录。保留现有网页、设备配对、队列、项目绑定和个人草稿流程。没有真实权限的能力请列出阻塞点，不得用预置会议、空成功或假回执通过验收。禁止将内部命令、配置、账号、转写或二进制上传公开仓库。

**验收主线**　员工在网页选「本机 WeLink CLI」生成一次性码，在自己电脑的助手中配对并选择登录自启。下次登录电脑后直接打开网页，选日期看到本人会议，单次会议可逐场导入。周期会议绑定项目并授权一次后，在网页关闭的情况下也能生成私人纪要。对有可信身份依据的主持人交办，可另行开启自动派单。其他员工不能读取这份草稿，也不能调用这台电脑。

## 1. 先确认改动边界

```text
员工浏览器 ──工作台登录会话──→ Java API ──→ 该组织、用户、设备的任务队列
                                          ↑
用户电脑的桌面助手 ──主动 HTTPS 领取和回执，WSS 接收唤醒──┘
        ↓ 固定程序、固定参数、标准输入输出
内网原生适配器 ──本人已登录会话──→ 本机 WeLink CLI
```

| 位置 | 已有实现 | 内网工作 |
| --- | --- | --- |
| 网页 | `frontend/src/teamops/WeLinkAssistant.vue`、`welink.ts`、`WeLinkTasks.vue` | 复用默认 CLI 配对、设备确认和会议选择。Web 端不执行进程，不接收登录凭据 |
| 服务器 | `backend-java/src/main/java/com/finflow/studio/teamops/TeamDevice*.java`、`backend-java/src/main/resources/team-devices.sql` | 发布数据库、API、前端和 HTTPS 代理。仅保管设备授权摘要、业务请求和必要结果。禁止在这里安装、登录或调用个人 WeLink CLI |
| 桌面助手 | `local-agent/main.go`、`worker.go`、`internal/welink/{connector,cli,contract}.go` | 复用配对、自启、凭据保存、队列领取和身份检查。不要加入远程 shell、任意程序路径、浏览器直连 localhost 或聊天记录采集 |
| 公司适配层 | 内部 CLI 及其真实接口由公司提供 | 优先在内网独立维护小型原生程序。若厂商 CLI 已直接满足下述协议，可直接配置。否则将下述固定命令转换成公司批准的调用方式 |

浏览器能识别工作台账号和经授权的设备，不能证明浏览器与 CLI 物理同机。首次必须在目标电脑核对指纹。新浏览器或手机需要显式选定本人的执行电脑。离线只在原设备排队，不能转给其他设备或服务器。单个系统用户配置目录只保留一份配对。禁止共用系统账号、复制 `device.dat` 或复用其他员工会话。

## 2. 在一台公司测试电脑上核对真实能力

1. 记录桌面系统、CPU 架构、已批准 CLI 的版本和程序签名。查阅本机帮助与公司接口文档，先用专用测试账号手动登录。确认能在不弹窗的后台用户会话里工作。不要收集密码、登录令牌、Cookie 或客户端数据库。
2. 逐项查清下表。只记录字段名、类型、错误类别和脱敏结果。找不到某条真实命令时不要猜参数。不能安全读取身份就停止 CLI 配对，无法读取转写时保留用户显式选择的文件夹导入方式。
3. 先完成 Windows 或团队实际使用最多的平台试点，验证后再发布到其他系统。企业程序若依赖交互式登录，由本机正式客户端完成，登录过期时提示用户重新登录。

| 必查项 | 需要确认 |
| --- | --- |
| 身份 | 真实组织稳定 ID、当前用户稳定 ID、未登录错误、是否能绑定同一会话执行查询 |
| 会议 | 日期和企业时区、分页、本人可见范围、实例 ID、开始时间、标题、稳定周期 ID |
| 转写 | 按实例读取的权限、转写尚未完成的状态、分段顺序、分页、正文长度及格式 |
| 发送 | 默认关闭。仅测试环境获准后检查固定收件目标、幂等键和服务端确认回执 |

## 3. 实现本机协议转换

建议在内网单独构建 `corp-welink-adapter`，Windows 使用 `.exe`。下表左列是本任务**自行定义的适配器参数**，不代表厂商已有同名命令。只接收固定子命令，并核对请求中的 `operation`。参考仓库 [完整连接协议](../local-agent/CONNECTOR.md) 与 [Go 校验规则](../local-agent/internal/welink/contract.go)。

| 固定参数 | 助手传入的字段 | 适配器应返回 |
| --- | --- | --- |
| `identity` | `jobId`、`operation=IDENTITY` | `{"account":"corp-17:user-204"}` |
| `list` | `jobId`、`operation=LIST`、`expectedAccount`、`date` | `{"account":"corp-17:user-204","meetings":[{"id":"occ-19","title":"项目周会","heldAt":"2026-06-18T09:30:00+08:00","seriesId":"series-3"}]}` |
| `import` | `jobId`、`operation=IMPORT`、`expectedAccount`、`meetingId` | `{"account":"corp-17:user-204","text":"获准导入的该场会议纯文本"}` |
| 可选 `send` | `jobId`、`operation=SEND`、`expectedAccount`、`target`、`text` | `{"account":"corp-17:user-204","receipt":"msg-17"}` |

表内数据仅用于说明协议。实际返回值必须来自当前授权的企业会话。

- 每次启动读取标准输入至 EOF，解析一个 UTF-8 JSON 对象。成功时标准输出只写一个 JSON 对象，退出码 0。禁止额外字段、重复键、空值、日志和进度文本。上限 512 KiB。失败时非零退出，不能把超时、无权限、账号异常或转换错误包装成空列表。诊断只记录操作类别、耗时和脱敏错误码。
- 配对前及每次读取、发送前，助手先通过 `IDENTITY` 校验当前真实身份。身份查询不会传入预期账号。业务请求必须再次验证并固定同一企业和人员会话，由服务确认结果所属账号。禁止回显请求的 `expectedAccount` 冒充验证。执行中切号时拒绝结果。外发无法保证身份与回执时保持禁用。
- 工作台账号与企业 WeLink 身份并非天然相同。现有检查是本机实际身份与本机 `expectedAccount` 一致。由 IT 按员工目录和受管终端配置发放个人预期身份。若制度要求服务器能证明企业身份与工作台 SSO 一一对应，另接公司签发的短期身份断言并在服务端验签，单靠配对码或助手自报的 `meetingSource` 无法证明这一点。
- `LIST` 只取查询日期在企业时区内的会议元数据，处理分页和重复项。仅确无数据时返回 `meetings: []`。最多 100 场，超出时明确报错，避免静默截断。标题单行，最长 200 个 UTF-16 代码单元。时间必须为 RFC 3339，日期前缀与查询日期一致。
- 每次会议使用唯一稳定的实例 ID。周期 ID 只能来自有可靠含义的来源，没有就省略 `seriesId`，不要按标题猜测。ID 限 1 至 128 个 ASCII 字母、数字或 `_.:@-`，排除单个或两个点。若原始 ID 不兼容，请在本机按账号安全持久化可逆查询映射，复用同一映射，不能暴露凭据。绑定单次会议优先于周期绑定。
- `IMPORT` 只读用户手选或已按下文周期授权复核通过的实例，按顺序合并获准转写，最多 60,000 个 UTF-16 代码单元。转写未就绪、为空、超限或无权读取时失败。禁止上传其他会议、联系人、私聊和无关文件。未经用户另行允许，不得将正文交给模型。项目绑定本身不会自动导入、发布或派单。
- `SEND` 单独审批。只允许本机配置的目标别名映射到固定地址。正文最多 2,000 个 UTF-16 代码单元。以 `jobId` 防重，仅收到真实的服务确认编号才算成功。进程启动后若结果不确定，人工核对，禁止自动补发。
- 不使用 shell 拼接命令、不依赖用户 PATH。程序必须为权限受控的原生绝对路径，不使用脚本、别名或符号链接。适配器调用厂商程序也使用固定绝对路径，不在命令行、日志或临时文件传递敏感正文。助手只提供有限环境变量，联调时检查公司 CLI 是否依赖额外环境和登录桌面。默认身份核验与本次业务调用共用 25 秒，允许配置 1 至 90 秒。

## 周期会议会后自动处理

### 第一阶段，让用户只授权一次

1. 升级 Web、后端、数据库脚本、反向代理、桌面助手和企业适配器。确认 `team_device_binding` 有 `auto_enabled` 等字段，`team_device_job` 有 `series_binding`、`series_version`、`auto_source`。旧绑定默认关闭。仅来源为 CLI 的有效授权可用。无需配置 SEND、WeTask 或模型即可生成工作台私人纪要草稿。
2. 在原 `LIST` 的每个周期会议实例中保留 `id`、`seriesId`、`title`、`heldAt`。增加真实结束时间 `endedAt`（RFC 3339）和最终转写是否就绪 `transcriptReady`（布尔）。不支持的字段省略。禁止用预约结束时间、标题相似度、等待固定分钟数或中间转写推断完成。转写生成延迟时下次检查再返回就绪。
3. 在项目连接中绑定整个周期，展开「会后自动处理」，点击「授权并开启」。要用组织模型时单独授权。助手空闲时约每 3 分钟取得本人授权的周期摘要及日期，按工作台时区补查今天和前两天。新版助手带上 `X-Databuddy-Series: 2` 并提供成功或失败回执。按需授权后，每轮额外补查一天，最远至 30 日窗口的首日，延长部分只生成私密草稿。见[检查计划与回执](teamops-devices.md#如何判断设备是否在线)。只处理授权保存后开始的场次，单场绑定例外优先。电脑需在线且用户已登录。没有规则时不调用 CLI 查会。
4. 助手本地匹配后仅上报命中的场次信息。服务器复核授权、版本、项目权限和重复记录，再通过原队列下发单次 `IMPORT`。适配器读取完整最终文本并验证账号，保持原始换行。未授权派单的请求维持原接口，禁止附加参会人员或发言人信息。单场处理失败、过期或超出补查期后可用原手动入口核对。

### 第二阶段，让主持人的明确交办进入个人待办

**先确认企业接口能证明谁在发言。** 无稳定身份、真实参会记录或权威的最终转写时，交付第一阶段，保留人工确认派单。单凭本机上报、声纹猜测、发言人文字标签或模型建议都不能授权派单。

- 在受信的企业服务中接入 Ed25519 签名接口。私钥保留在企业密钥服务中。工作台后端配置 `FINFLOW_TEAMOPS_SERIES_PUBLIC_KEY`，值为 Ed25519 公钥的 X.509 SubjectPublicKeyInfo DER 标准 Base64 单行文本。重启生效，空值或错误公钥格式会禁用开启派单。个人助手、网页和安装包均不持有签名私钥。
- 主持人另行勾选「自动派发主持人明确交办的任务」后，该类 `IMPORT` 在原标准输入增加 `"requestAttestation":true`。企业适配器通过受管身份向内部服务请求本次证明。内部服务需独立核验当前租户、领取任务的用户与设备、项目授权、有效任务编号和指定场次，依据权威数据读取该场最终转写、主持人和发言归属。建议在内网增加只读的授权核验接口，或在后端同一信任域完成核验。不能为桌面传入的任意 JSON 签名。不得在服务器运行员工 CLI。
- 主持人必须是本次授权人。按公司目录将真实员工稳定 ID 映射到工作台登录名。`participants` 只含经核验且当前有资格参与该项目的参会人。不要按昵称猜人。按原始正文从 1 开始计算行号，空行占位，CRLF 算一次换行。给出所有已核验的主持人发言行，包含撤回、更正。不能确定发言人，或无法按行保留准确对应关系时，省略证明。
- 内网签发端可直接复用 [Python 签发库](../scripts/teamops_bridge/series.py)。将仓库的 `scripts` 加入服务导入路径，下面的变量由服务端核验后提供。

```python
from teamops_bridge.series import sign_series

attestation = sign_series(
    sign=trusted_key.sign, tenant=tenant_id, host=host_username,
    job_id=import_job_id, meeting_id=occurrence_id, series_id=series_id,
    held_at=held_at_rfc3339, title=title, transcript=final_text,
    participants=verified_eligible_usernames,
    verified_host_lines=all_verified_host_line_numbers,
)
```

适配器将返回值作为 `attestation` 字符串，与真实 `account` 和原封不动的 `text` 一并写入标准输出。没有证明时省略该字段。签名格式为 `base64url(payload).base64url(signature)`，两段均不含填充，签名输入是第一段的 ASCII 字节。版本 1 包含租户、主持人、任务号、会议及周期 ID、开始时间、标题、原文 UTF-8 的 SHA-256、参会登录名和行号。不得缓存跨任务重放。服务端校验见 [TeamSeriesProof.java](../backend-java/src/main/java/com/finflow/studio/teamops/TeamSeriesProof.java)。

### 内网验收

用获准的真实测试周期和两个测试账号，关闭网页，验证前后两场各产生一份私人纪要。检查未结束、转写未就绪、授权前、无关周期和单场例外都不会被自动导入。观察重复扫描、离线恢复和暂停时在途任务的处理。主持人说「陈静跟进预算复核。」时，唯一匹配且实际参会的陈静应只收到一条任务，主持人能看到进度，陈静不能由任务查看整份私人纪要。再验证同名、撤回、非主持人发言、正文变更、证明重放、无签名时不自动派单。若企业转写格式与解析器不一致，请用脱敏样例扩展测试后再上线。

仓库回归可运行 `PYTHONPATH=scripts python3 -m unittest discover -s scripts/teamops_bridge/tests`，并按 `python3 scripts/verify-teamops-series.py --help` 执行浏览器验收。后者通过 HTTPS 设备协议验证签发、验签、隔离和分派，不包含公司私有 CLI 与身份服务。

## 4. 由 IT 发放个人配置

在**员工个人系统账号**下创建 `welink-cli.json`。以下为 Windows 上述适配器的配置结构。请按本机安装路径、公司稳定身份和真实程序接口替换。禁止将同一账号的配置复制到整组员工。

```json
{
  "executable": "C:\\Program Files\\Company\\Databuddy\\corp-welink-adapter.exe",
  "expectedAccount": "corp-17:user-204",
  "commands": {
    "IDENTITY": ["identity"],
    "LIST": ["list"],
    "IMPORT": ["import"]
  },
  "timeoutSeconds": 25
}
```

| 系统 | 配置位置 |
| --- | --- |
| Windows | `%APPDATA%\Databuddy\local-agent\welink-cli.json` |
| Linux | `~/.config/Databuddy/local-agent/welink-cli.json`，配置了 `XDG_CONFIG_HOME` 时替换 `~/.config` |
| macOS | `~/Library/Application Support/Databuddy/local-agent/welink-cli.json` |

Unix 目录由本人持有且权限 0700，文件 0600。Windows 限制目录和文件 ACL。不要把个人配置放入公共安装包。安装包里的 `welink.example.json` 是文件夹示例，不能用于 CLI 绑定。CLI 会议模式不要设置 `exportDir`。如果同时配置文件夹与 CLI 发送，会议来源仍是 `EXPORT`。

## 5. 未配对时先做本机自检

先在获准的测试电脑登录 WeLink，在新版助手解压目录运行。日期换成测试账号有已知会议的一天。首条只核验登录身份，第二条完成身份核验并调用一次只读会议列表。不要用正式用户的日程做自动测试。

Windows PowerShell

```powershell
.\local-agent.exe check-cli
.\local-agent.exe check-cli --date 2026-06-18
```

Linux 或 macOS

```sh
./local-agent check-cli
./local-agent check-cli --date 2026-06-18
```

临时测试个人配置可加 `--config` 和**绝对路径**。自检只输出通过状态及场数，不读写配对、连接工作台、导入转写或发送消息。成功退出码为 0。先核对当天数量，再测试登出、切换到其他企业或人员、切换回正确账号。错误身份必须失败。已知有会议却返回 0 时，核对时区、分页、授权范围、CLI 版本和后台运行时的配置目录。

## 6. 发布并配对

1. 从 `codex/teamops` 取得同一版本的后端、网页、数据库脚本和助手。先在隔离环境备份数据库并发布 Web。检查 `team-devices.sql` 中两张表的 `meeting_source` 已生效。启用用户登录和 `FINFLOW_TEAMOPS_DEVICES_ENABLED=true`。服务器不得配置员工 WeLink 账号、桌面、CLI 路径或凭据池。
2. 公司网关向员工电脑提供受信的 HTTPS 域名。允许 `/device/teamops/{pair,status,claim,receipt,series,series/ready,series/checked}` 的 POST 请求以及 `/device/teamops/wake` 的 WSS 升级。保留授权头，关闭敏感报文日志。禁止在个人电脑开放入站监听端口。WSS 仅负责唤醒，失败后使用 HTTPS 轮询。
3. 在受控构建机使用 Go 1.26+、Python 3.11+ 以及经批准的依赖源。下面从仓库根目录执行，以 Windows x64 为例。macOS 和 Linux 可按实际架构选择 `darwin-arm64`、`linux-amd64` 等目标。

```sh
(cd local-agent && go mod verify && go test ./... && go vet ./...)
python3 scripts/package-teamops-device.py --version pilot-1 --target windows-amd64
```

4. 产物在 `artifacts/teamops-device/`。脚本产生未签名 ZIP，企业发行须按公司制度签名、校验、试装。Windows 的启动程序会校验后台程序摘要，签名后台程序后再嵌入摘要构建启动程序，签名完成后计算最终 ZIP 清单。建议用公司软件中心独立分发助手、受信适配器与每人配置。若网页分发助手，参考[安装包配置](teamops-devices.md)，使用 `docker-compose.devices.yml` 挂载只读目录，提供 `FINFLOW_TEAMOPS_DEVICE_PACKAGE_PATH` 和 `FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256`。严禁在公共 ZIP 中包含个人配置、会话和厂商私有材料。
5. 在工作台打开「团队工作台 → WeLink 助手 → 本机 WeLink CLI」。本机启动 `Start.cmd` 或 `./local-agent start`，输入公司工作台 HTTPS 地址和设备名。网页点「生成配对码」，仅在该台电脑输入 20 位一次性码。核对双方显示的工作台账号、组织、设备名、指纹、会议来源及权限。在网页确认，在电脑输入 `YES` 开启登录桌面自启。临时测试可输入 `ONCE` 仅前台运行。
6. 在项目连接里打开「从 WeLink 选择会议」，核对执行电脑、日期和会议。测试「绑定本次」与手动导入，再按上文测试「绑定整个周期」及独立的自动处理授权。纪要发布仍需本人确认。
7. 同一浏览器一般记住已确认的设备。授权有效期 90 天，撤权、成员或账号会话版本变化可能提前使其失效。登录自启要等员工登录操作系统桌面。网页登录不能唤起离线电脑。更换来源、个人配置或证书前，先在网页处理在途任务、撤权，再在员工电脑运行 `local-agent forget` 并重新配对。撤权会清理原设备的项目会议绑定，请先记录必要的非敏感迁移信息。

### 配对排障

| 现象 | 先检查 |
| --- | --- |
| 助手只显示转写文件夹 | 本机个人配置路径、当前系统用户和读取权限。CLI 会议配置必须同时有 IDENTITY、LIST 和 IMPORT，不能含 exportDir |
| 配对码无效或登记被拒绝 | 网页与助手来源是否一致、是否均为新版本、是否超过 5 分钟或重新生成过码。旧版待配对记录拒绝后重试 |
| 网页显示旧版未标明来源 | 历史授权保留，但不会推断为 CLI。需重新确认 CLI 身份时，按上一步撤权并重新配对 |
| 自检通过，网页一直离线 | 检查设备是否两端确认、当前用户是否已登录桌面、HTTPS 证书链、代理、状态与领取接口、登录启动项是否被系统策略禁用 |
| 能查会议但不能导入 | 检查本人转写权限、转写是否就绪、实例 ID、结果有效期、项目权限及导入授权 |
| 已经提交发送但无确认 | 在本人 WeLink 中人工核对，禁止自动补发。试点默认禁用发送 |

## 7. 交付前验收

| 场景 | 通过条件 |
| --- | --- |
| 真实 CLI | 身份和指定日期会议数量与官方客户端一致。转写只对应指定场次。未登录、切号、无权读取均失败，不泄露正文 |
| 两个员工、两台同名电脑 | A 的网页只能查看和调用 A 的设备，B 无法查看 A 的请求、草稿或设备凭据。新浏览器即使只有一台电脑也需显式选择 |
| 错误来源与重放 | 文件夹助手使用 CLI 码被拒绝，反向也被拒绝。过期码、已使用的码、错误指纹不能完成授权 |
| 离线、换机、重启 | 执行电脑下线后请求仅在原队列等待或过期，不能改交服务器或另一台电脑。本人登录桌面后助手自动恢复，已撤权设备不能领新任务 |
| 周会与单次例外 | 周期有稳定 ID 才出现整组绑定。同场次单独绑定优先，解除后恢复周期关联。绑定动作本身没有上传转写 |
| 安全与数据最小化 | 企业 CLI 进程只在测试用户电脑出现。工作台服务器无 CLI 可执行文件及 WeLink 登录凭据。用测试数据核验网关与日志不记录敏感正文、授权头或配对码 |
| 发布与回退 | 完成公司签名、散列校验、单人试装，再做小组灰度。异常时停用设备通道、核对在途操作及不确定外发，按需撤权、停用自启，保留原工作台任务 |

仓库回归入口为 `TeamDevicesTest`、`TeamDeviceSocketTest`、`frontend/tests/teamWeLink*.test.mjs`、`go test ./...`、`scripts/verify-teamops-device.py` 和 `scripts/verify-teamops-autostart.py`。浏览器回归使用真实桌面助手和授权文件夹，Go 协议测试使用受控进程。它们不能代替上述真实企业账号与 CLI 验收。

交付物包括内网适配器源码和构建脚本、支持版本与权限清单、脱敏配置模板、签名发行包与摘要、逐项验收记录、灰度及回退操作。记录每项的实际结果、未通过原因和处理人。不要将真实账号、配对码、密钥、会议内容或公司私有命令复制到公开仓库。
