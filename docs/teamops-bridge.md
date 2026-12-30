# 内网 Agent 接入 TeamOps

企业适配器保存在 Studio 工作树之外。把 `scripts/teamops_bridge/` 打成独立 wheel，安装到该适配器自己的 Python 环境中。常规接入和群配对仅依赖 Python 3.11+ 标准库。可选的聊天片段转交还需 `cryptography`。Java 端先按[企业接入说明](teamops-enterprise.md)配置租户、授权、员工和项目映射，并为内网 Agent 开通工作台的 HTTPS 地址。

对话中的跨系统查询和操作使用 1.8.0 新增的 `Adapter.agent_once`。1.8.1 在写操作回执传输中断或收到 500、502、503、504 时，只补传一次原回执。不会重复执行企业操作。请先升级全部 Java 实例，再切换 SDK。参阅[内网适配与验证任务](teamops-agent-connections.md)。已有个人待办、项目读取、设备协议继续可用。

**1.10.0 增加可选的 WeTask 会话恢复。** 已有 `Adapter.check_account_once(verify)` 原样可用。只有企业授权服务支持核实并恢复同一 WeTask 实例、同一工号的有效既有委托，才接入关键字参数 `resume_session`。先查 MCP 实际登录身份，明确未登录才尝试恢复一次，随后重新独立查验。未授权、已撤销或需要交互时引导员工打开授权页。禁止用工号、Studio SSO 登录成功、设备配对成功或 WeLink 登录状态替代本人委托。SDK 不接收员工凭据。

1.9.1 起，保留的 `personal` 通道仅可使用 WeTask 的 `ready`、`check_account_once` 和 `list_todos_once`。接入方式见[按工号核验和读取本人待办](teamops-work-accounts.md)。组织进程继续使用自己的配置，网关和 Java 独立执行权限检查。

1.9.0 增加 WeTask 团队工单的 `workspace_files_once` 和 Outlook [已确认纪要附件](teamops-meeting-followup.md)。两项能力分别配置，默认关闭。启用前请检查 `contract` 中的 WeTask 方法和 Outlook 的 `minutesAttachment`，并完成对应适配和回执验证。

按任务读取纪要、邮件、工单或网页的接入和验证见 [AI 成员资料查询与成果交付](teamops-crew-tools.md)。

项目由 WeTask 管理并自动写回工单进度的站点，另见[项目、个人进展与双向核对](teamops-wetask-workspace.md)。该模式需使用 1.7.0 或兼容版本的 SDK，按[自动建单与本人待办](teamops-wetask-automation.md)在仓外适配层实现派单人校验、本人全量查询与幂等核对。

**交给内网 Agent 的工作**按接入范围选择。仅同步输入时只需第一项，外发需要第二、三项，个人账号核验使用第四项。

1. 验证上游身份、事件签名、权限和会议授权，读取获准的数据，按下文将每条事件转成 `dict`。由内网服务持久保存上游游标和待确认事件。
2. 有外发需求时实现同步函数 `deliver(job) -> Receipt`，调用公司批准的发信或建单接口。独立配置上游凭证、超时和幂等措施。
3. 实现只读核对函数 `lookup(idempotency_key) -> Receipt`，遇到无法确定的结果转人工。内部接口和 WeTask MCP 工具名由内网人员按实际清单选择。
4. 按[工作账号接入与会话恢复示例](teamops-work-accounts.md)完成 WeTask 本人核验。个人通道单独部署，组织进程按其范围另启[本人项目查询](teamops-wetask-projects.md)循环。员工在工作台选择授权范围，在本机 Windows 助手核对工号和指纹并确认连接。WeLink CLI 仅运行在员工本机，不加入桥接服务、服务器或容器。

工作台处理用户审批、租约、回执和任务状态。SDK 不启动定时器、不监听网络端口、不自行登录企业系统。不要给模型开放桥接令牌、任意 HTTP 请求、发送或核对权限。

## 独立安装与升级

在干净的产品源码目录用 Python 3.11+、setuptools 68+ 和 wheel 构建。以下命令使用事先准备的构建工具，禁用下载。运行前将 `BRIDGE_RELEASE` 设为仓库外本次发布独占的空目录，`BRIDGE_VENV` 设为仓库外的新虚拟环境路径。正式发布应由可信构建系统签发制品清单，并在安装端核对批准的摘要。

```sh
mkdir "$BRIDGE_RELEASE/src"
cp scripts/teamops_bridge/*.py scripts/teamops_bridge/pyproject.toml "$BRIDGE_RELEASE/src/"
python3 -m pip wheel --no-index --no-deps --no-build-isolation -w "$BRIDGE_RELEASE" "$BRIDGE_RELEASE/src"
sha256sum "$BRIDGE_RELEASE"/databuddy_teamops_bridge-*.whl
python3 -m venv "$BRIDGE_VENV"
"$BRIDGE_VENV/bin/python" -I -m pip install --no-index --no-deps "$BRIDGE_RELEASE"/databuddy_teamops_bridge-*.whl
"$BRIDGE_VENV/bin/python" -I -m teamops_bridge contract
"$BRIDGE_VENV/bin/python" -I - <<'CHECK'
from inspect import Parameter, signature
from teamops_bridge.v1 import Adapter, contract

spec = contract()
required = {"check_account_once", "list_projects_once", "list_todos_once"}
param = signature(Adapter.check_account_once).parameters.get("resume_session")
if (spec["protocol"] != "teamops-bridge/v1" or spec["version"] != "1.10.0"
        or not required.issubset(spec["providers"]["wetask"]["methods"])
        or param is None or param.kind is not Parameter.KEYWORD_ONLY or param.default is not None):
    raise SystemExit("桥接版本或 WeTask 接口不匹配，停止切换")
CHECK
```

仅复制源码和构建定义，避免旧 build 或 egg-info 文件混入新 wheel。安装后检查 contract，确认 WeTask 的 methods 包含 `check_account_once` 和 `list_projects_once`，不能只核对版本号。Windows 使用虚拟环境下的 `Scripts\python.exe`。需要聊天转交时另外从获批软件源安装 `cryptography`。请勿使用可编辑安装、长期引用源码路径或直接编辑已安装包。内网的 WeTask MCP、Outlook、受信 WeLink 事件服务分别保留自己的程序、依赖、凭证、上游游标与幂等记录。员工电脑的 WeLink CLI 仍按[本地助手协议](teamops-welink-cli-intranet.md)运行，服务端不启动员工 CLI。

`contract` 离线返回本包的 `protocol`、`version`、各服务的 `methods`、事件类型及必选和可选字段、外发任务字段、各服务的 `payloadFields` 和回执状态。该命令不读企业配置或领取任务。当前协议为 `teamops-bridge/v1`，包版本为 `1.10.0`，继续支持 WeTask 专用的 [list_projects_once 本人项目查询](teamops-wetask-projects.md)。升级时先在新环境确认协议、依赖字段与能力，执行 `status` 和真实场景验收。协议不匹配应停止切换。保留旧版 wheel、虚拟环境与配置，切换时停止旧实例并核对在途回执，避免同时运行两个上游同步器。服务端数据库回退仍按[部署说明](teamops-production.md)进行。

## 内网程序如何迁移

旧的 `Bridge.from_env()` 接口仍可用。将原来散落在产品仓库的厂商 SDK 调用、鉴权、字段映射和事件去重移到内网专用目录的独立服务。该服务主动导入 [v1 接口](../scripts/teamops_bridge/v1.py)。不在配置中指定任意模块、命令或脚本路径。程序负责调度，SDK 每次调用只做明确的一步。

```python
from teamops_bridge.v1 import Adapter, Receipt, contract

def bind_wetask(studio_tenant_id, deliver, lookup):
    spec = contract()
    required = {"ingest", "links", "dispatch_once", "reconcile_page"}
    if spec["protocol"] != "teamops-bridge/v1" or not required.issubset(spec["providers"]["wetask"]["methods"]):
        raise RuntimeError("WeTask 适配协议不兼容")
    client = Adapter(tenant=studio_tenant_id, provider="wetask", deliver=deliver, lookup=lookup)
    client.ready()
    return client
```

`studio_tenant_id` 必须来自企业服务核验过的 Studio 租户映射。SDK 对照本进程的租户和服务配置，错配时在网络请求前拒绝。SDK 无法自行验证厂商账号所属租户，企业服务须独立核实。不同身份使用不同进程和授权范围。

| 调用 | 行为 |
| --- | --- |
| `client.ingest(event)` | 将一条已验签、标准化的输入按绑定服务固定送到会议、日程或进度端点。厂商消息不能指定工作台路由。核对返回结果后再提交上游检查点 |
| `client.workspace_once(execute, lookup)` | 仅 WeTask。投递一项已经确认的项目变更或任务进度，不确定时只核对原幂等键 |
| `client.check_account_once(verify, resume_session=resume_existing_delegation)` | 仅 WeTask。两个回调均同步，第二个可省略。只在 `verify` 返回 `None` 时调用恢复回调，恢复返回 `True` 后必须再核验一次。方法返回值仅表示是否处理了一条核验请求，实际状态看回执 |
| `client.list_projects_once(lookup_projects)` | 仅 WeTask。按已验证的个人委托读取项目编号、名称，空队列返回 `False` |
| `client.list_todos_once(read_my_todos)` | 仅 WeTask。读取实际员工的所有未结待办，SDK 按页提交并校验归属。见[个人待办接入](teamops-wetask-automation.md) |
| `client.todo_files_once(execute, lookup)` | 仅 WeTask。独立消费[已确认的多份成果](teamops-wetask-files.md)，上游必须能够整组提交、幂等查回执。 |
| `client.todo_action_once(execute, lookup)` | 仅 WeTask。处理 [个人工单动作和所选附件](teamops-wetask-personal.md)，结果不明时仅通过幂等键查询 |
| `client.links(after="", size=100)` | 仅 WeTask。读取授权任务关联，核对项目、工号和版本 |
| `client.dispatch_once()` | 仅 WeTask、Outlook。配置外发时必须同时提供同步的 `deliver(job)` 和 `lookup(idempotency_key)`。空队列返回 `None`，否则返回工作台确认的状态。回调签名不合规时不领取任务 |
| `client.reconcile_page(after="", size=100)` | 可只配置 `lookup`。返回 `sent`、`failed`、`unresolved`、`next_after`。查询异常、无效返回或未知结果只增加待核对数。只补交已核实回执，绝不再次调用 `deliver`。传回 `next_after` 至空字符串，每轮从头重新检查未决项 |
| `client.pair_group(...)`、`client.share_chat(...)` | 仅 WeLink。签名与下方旧接口相同，保留用户主动分享要求和加密路径 |

没有外发需求时不传两个回调。两种回调均返回 `Receipt`，其证据要求见[领取、外发与核对](#领取外发与核对)。保留原有幂等键，处理超时和下游异常时先对账。不能把 SDK 异常解释为外发失败。内网适配器不得记录凭证、完整请求或工作内容。

## 部署与连通性

一个进程对应一个租户和一种服务。由部署系统注入变量，密钥仅供该服务使用。变更配置后重建客户端。内网 Agent 无需读取 Java 端完整的密钥文件。

| 环境变量 | 取值 |
| --- | --- |
| TEAMOPS_BRIDGE_URL | 工作台 HTTPS 源，如 `https://team.internal.example:8443`。不带账号、路径、查询或片段 |
| TEAMOPS_BRIDGE_TENANT | 工作台租户 ID |
| TEAMOPS_BRIDGE_PROVIDER | `welink`、`outlook` 或 `wetask` |
| TEAMOPS_BRIDGE_TOKEN | 该租户对应服务的桥接令牌值，32–512 个字符，无 Bearer 前缀。通过密钥服务注入，不写入仓库、参数或日志 |
| TEAMOPS_BRIDGE_TOKEN_FILE | 直接令牌的替代方式，填写受保护文件的绝对路径。只读挂载单行 ASCII 令牌，可有末尾换行。与非空 TEAMOPS_BRIDGE_TOKEN 互斥 |
| TEAMOPS_BRIDGE_CA_FILE | 可选，内部 CA 的 PEM 文件路径。省略时使用系统信任库 |

从适配器运行环境执行只读检查。

```sh
"$BRIDGE_VENV/bin/python" -I -m teamops_bridge status
```

退出码 0 表示 `GET /internal/teamops/{tenant}/{provider}/ready` 通过。此检查仅验证工作台的地址、TLS 和桥接授权，不领取任务，也不检查上游企业账号。客户端直连、核验证书及主机名，禁用重定向，忽略代理环境变量。每次套接字操作超时 15 秒，单次请求和响应正文分别上限 1 MiB。按部署要求给进程另设运行时限。

## 三种输入

下例供已在使用 `Bridge` 的适配器维护旧接口。使用 v1 的新程序直接调用 `client.ingest(event)` 即可。

```python
from teamops_bridge import Bridge, BridgeError, Receipt

bridge = Bridge.from_env()

def ingest(event):
    handlers = {"welink": bridge.import_meeting,
                "outlook": bridge.sync_calendar,
                "wetask": bridge.progress}
    return handlers[bridge.provider](event)
```

字段定义见 [events.py](../scripts/teamops_bridge/events.py)。仅传下列业务字段，不转发上游原始响应、访问令牌或客户端提供的路由。所有时间点使用带时区的 ISO 8601，如 `2026-05-13T08:00:00Z`。时区使用 IANA 名称，如 `Asia/Shanghai`。员工 ID 和项目映射以管理员登记为准，不能按姓名猜测。

| 输入 | 必填 | 选填或条件 |
| --- | --- | --- |
| WeLink 转写 `import_meeting` | externalId、hostEmployeeId、participantEmployeeIds、title、transcript、heldAt、timeZone、consent | unitId、projectId 为本地 ID。可附 agenda、calendarId 和 verifiedHostLines |
| Outlook 日程 `sync_calendar` | externalId、organizerEmployeeId、version、cancelled | 可附 seriesId。正常日程还须提供 title、startsAt、endsAt、timeZone。取消时省略这四项 |
| WeTask 进度 `progress` | eventId、externalId、employeeId、projectKey、sourceVersion、version、action | reason、progress、note、nextStep、eta、evidenceUrl、noEvidenceReason 按动作填写 |

- **Outlook 日程**。每次例会都有独立的 `externalId`。周期日程另传稳定的 `seriesId`，同一系列各期共用。编号最长 512 个 UTF-16 代码单元，不能含控制字符或首尾空白。版本从正整数开始，修改或取消时递增。取消也可附系列编号，后续更新省略该字段会保留已知系列，同一实例改换系列则返回 409。
- **WeLink 转写与项目**。用 WeLink 的单次会议实例 ID 填 `externalId`。关联 Outlook 时，`calendarId` 必须是同一主持人已同步且未取消的日程实例 `externalId`，不能填系列编号。没有可靠关联就省略。工作台优先应用该主持人的单次日程绑定，其次应用系列绑定。已有绑定可省略 `projectId` 和 `unitId`，若传入不同项目或部门会返回 409。没有绑定时可显式提供本地项目 ID。权限撤销时停止导入，不移除关联绕过权限。
- **会议授权**。确认获得处理授权后才传 `consent=True`。参会工号列表可空，至多 1000 人，转写最多 10 万字。导入生成主持人私有的纪要草稿，符合下文条件时另行派发站内任务。成功返回 `meetingId` 和 `assignedCount`，同内容重放返回 `replayed=true`。
- **WeTask** 用 `bridge.links(after="", size=100)` 分页读取关联。逐页传回 `nextAfter`，空字符串结束，每页最多 200 条。每行含 taskId、externalId、employeeId、projectKey、linkedAt、version、status、sourceVersion、needsReconciliation。有效关联还提供 progress、updatedAt 和 source。source 为 WETASK 表示当前任务版本来自已应用的 WeTask 事件，避免回写同一变更。过滤关联前的历史动作。若需核对或外部项目、实际操作人工号与绑定不一致，暂停同步。不要将绑定人的工号用作事件来源证明。
- **进度顺序**。以工作台当前任务版本填 `version`，以同一外部任务严格递增的正整数版本填 `sourceVersion`。按源顺序传递，`eventId` 在租户内唯一且稳定。事件和任务编号均满足 `[A-Za-z0-9_:.@/-]{1,160}`。支持 CLAIM 认领、PROGRESS 更新（note 和 0–100 整数 progress）、BLOCK 阻塞（reason）、RESUME 恢复、SUBMIT 送验（note 及 evidenceUrl 或 noEvidenceReason）。外部完成映射到 SUBMIT，仍需工作台独立验收。成功返回 APPLIED、DUPLICATE 或 STALE，分别表示应用、重复或已过时。
- **输入重放**。先保存完整标准化事件，得到确认后推进游标。网络中断可原样重传，包括原始工作台版本，不要重新生成事件 ID。同一编号或版本改动内容可能返回 409。出现 403 或 409 时核对授权、项目、人员和版本，不要自动覆盖。

## 自动派单需要可信发言人

主持人在工作台为指定组织和项目开启规则后，**新会议首次导入**时，服务端可对主持人明确交给参会人的事项派发站内任务。任务会向有权查看的人展示引用的片段。会议纪要仍需单独发布，向 WeTask 建单也需另行确认。

从已核验的 WeLink 身份元数据取得主持人和逐段发言人的工号。每一段都必须是同一人的原话，无法确定、混合发言或只有文字标签的段落传 `None`。不要用正文中的人名、“主持人”前缀、模型推断或上传表单的声明作证明。完全没有可信身份的转写可省略 `verifiedHostLines`，只导入草稿。

```python
from teamops_bridge import transcript_fields

def import_segments(metadata, host_employee_id, segments):
    # segments 是按原顺序排列的 (已核验的发言人工号或 None, 原话) 二元组
    fields = transcript_fields(host_employee_id, segments)
    return bridge.import_meeting({**metadata, **fields})
```

`metadata` 由适配器按上表准备，包含授权标记、参会工号、准确的组织和项目范围等。辅助函数会同时生成 hostEmployeeId、transcript、verifiedHostLines，生成后不得再编辑或重排原文。行号从 1 开始，空行也占行号，只标注非空行，不能重复，最多 5000 项。用 `assignedCount` 查看这场会议已自动派发的任务总数，重放不会再次派单。

## 可选的 WeLink 私聊片段转交

用户先在自己的工作台网页开启一次接收，保持原页面打开，再在 WeLink 中主动选取文字，明确分享给获批的企业机器人。单次最多 8192 个 UTF-8 字节。仅允许投递到**已核验发送人自己的接收窗口**，有效期 5 分钟。这个功能独立于会议导入、自动派单和外发队列。

**机器人是必须信任的明文处理方。** WeLink 和机器人在加密前能接触用户选中的原文。工作台提供接收公钥，因此也要信任工作台和部署的网页代码。SDK 不读取历史会话、剪贴板、屏幕或本地数据库。不要订阅、监听或批量转发私聊，不要将普通消息和群聊作为自动输入。机器人侧应停用正文日志、异常现场采集和原文持久化，避免将片段传给模型。网关日志须对查询参数中的工号脱敏。

1. 管理员仅为获准的租户配置 `welinkToken`、`chatEnabled: true` 和人员映射。机器人环境设置 `TEAMOPS_BRIDGE_PROVIDER=welink`，从公司批准的软件源安装 `cryptography`。只有调用转交方法才需要该包，缺少时直接停止。
2. 适配器验证 WeLink 事件签名、租户、发送人、用户主动分享动作和事件时效，按可信事件编号去重，拒绝自动重放。发送人工号只取自已验证的身份映射，不使用消息内容、转发原作者、姓名或用户填写的目标。不能核实主动分享时不调用。
3. 仅在上述检查通过后，将这一个片段交给 SDK。参数 `explicit_share` 须为布尔真值，不从正文解析。不要把私聊片段交给通用的 `ingest`、会议导入或输入重放逻辑。

```python
def on_verified_private_share(sender_employee_id, selected_text, confirmed_by_sender):
    return bridge.share_chat(sender_employee_id, selected_text, explicit_share=confirmed_by_sender)
```

SDK 通过 `GET /internal/teamops/{tenant}/welink/chat-key?employeeId=…` 取得当前窗口的临时公钥，检查窗口 ID、到期时间和 RSA 公钥格式。每次独立生成 256 位 AES 密钥和 12 字节随机 IV。AES-GCM 以窗口 UUID 原文的 UTF-8 字节为附加认证数据，密文包含 16 字节认证标签。使用浏览器的 RSA-2048 公钥和 OAEP（SHA-256、MGF1-SHA-256、空标签）加密 AES 密钥。向同路径前缀下的 `POST /chat-transfer` 提交工号、窗口 ID、主动分享标志及标准 Base64 编码的密钥密文、IV 和正文密文。工作台接口可见身份和传输元数据，SDK 不传聊天明文。

成功返回 `{"state":"READY"}` 说明密文已交给工作台。需回到原浏览器页面确认接收。未开启窗口、已过期或已接收时可能返回 409。超时或丢失响应时先查看原页面。SDK 只提交一次，不自动重试。需要重新转交时请用户重新打开接收窗口并再次主动选择分享。

## WeLink 项目群配对与主动分享

同样要求租户已开启 `chatEnabled`，使用上文的受信机器人。配对只确定来源群对应的项目，不授予机器人读取群历史的权限，也不会把片段广播给群成员。

1. 在工作台项目内申请一次性配对码。配对码为 32 位 Base64URL 字符，有效期 10 分钟。通过获批的机器人交互提交，避免在群里公开。用可信 WeLink 事件确定申请人工号和群 ID，并向企业系统核实申请人当前是该群管理员。工号和群 ID 各限 256 个 UTF-16 代码单元，不含空白或控制字符。不得从聊天正文、群名或用户输入推定管理员身份和群 ID。
2. 仅在核验通过后调用 `pair_group`。它将 `code`、`employeeId`、`groupId` 和布尔值 `verifiedAdmin=true` 提交到 `POST /internal/teamops/{tenant}/welink/pair`。服务端核对配对码申请人及项目权限，成功返回 `projectId`。无权、码过期或已用会返回 403，绑定冲突返回 409。先核对工作台状态，不自动重放或覆盖。
3. 群内分享仍需本人在浏览器开启接收并明确选择片段。始终把可信的来源群 ID 作为 `group_id` 提交。服务端用它核验已绑定项目和发送人权限，成功时返回 `state=READY` 和对应的 `projectId`。群 ID 缺失、来源不明或权限核验失败时停止，不改走个人分享。

```python
def on_verified_pair(code, employee_id, group_id, admin_verified):
    return bridge.pair_group(code, employee_id, group_id, verified_admin=admin_verified)

def on_verified_group_share(employee_id, group_id, selected_text, confirmed_by_sender):
    if not group_id:
        raise ValueError("无法确认来源群。")
    return bridge.share_chat(employee_id, selected_text,
                             explicit_share=confirmed_by_sender, group_id=group_id)
```

群分享的加密方式与个人分享一致。SDK 只在 `chat-transfer` 请求体另附 `groupId`，由工作台确定项目。群 ID 是服务端可见的路由元数据。机器人和网关均不得记录配对码、群 ID、原文或请求体，禁止把它们发送给模型或放入异常跟踪。

## 领取、外发与核对

仅 Outlook 和 WeTask 支持。用户确认发送邮件、正式派发企业项目任务或人工批准旧任务的建单后，内网调度器可调用下列函数。形参 `deliver` 和 `lookup` 是由公司提供的同步函数，需限制运行时间并关闭下游写操作的隐式重试。

```python
def dispatch(deliver):
    return bridge.dispatch_once(deliver)

def reconcile_page(lookup, after=""):
    page = bridge.uncertain(after=after)
    for row in page["items"]:
        verified = lookup(row["idempotencyKey"])
        if verified.outcome in ("SENT", "FAILED"):
            bridge.reconcile(row["id"], row["lease"], verified)
    return page["nextAfter"]
```

`dispatch_once` 最多领取一项，空队列返回 `None`。处理函数收到 id、objectId、version、leaseUntil、idempotencyKey、payload。自动建单时还会收到顶层 `actorEmployeeId`，需核实派单人的委托、项目和指派权限，不得将 `payload.ownerEmployeeId` 误作派单人。把幂等键传给支持查重的上游，或用受保护的持久记录建立对应关系。租约为 120 秒，须预留回执时间。把外部内容视为普通数据，按审批内容原样执行，不追加收件人、指派对象或其他操作。

| 服务 | payload 字段 | 成功条件 |
| --- | --- | --- |
| Outlook | sender、recipients 数组、subject、body 纯文本，可选 attachment | 已核验发送身份且服务已受理，取得可核对的受理编号。启用附件时，回执必须同时返回已发送附件的 SHA-256。受理不保证到达收件箱 |
| WeTask | title、description、criteria、ownerEmployeeId、projectKey、dueAt、priority | 已创建并核实目标项目及负责人的任务，取得稳定任务 ID |

- `Receipt.sent(external_id)` 表示已核实成功。编号满足 `[A-Za-z0-9_:.@/-]{1,160}`。WeTask 的编号必须是真实外部任务 ID，成功回执会建立进度关联。
- `Receipt.failed()` 只用于能证明未执行的情况。重新发送须回工作台确认。仅凭超时、未查到或没有返回编号，不能认定失败。
- `Receipt.uncertain()` 表示结果未知。处理函数抛出异常或返回无效值时，SDK 也按 UNCERTAIN 报告。领取后中断或回执丢失时，服务端未完成的租约到期也会进入待核对列表。SDK 不会重试业务动作。
- `dispatch_once` 返回工作台确认的状态。若抛出 `BridgeError`，只记录安全错误信息和可选的 `status`，不要记录任务、正文、租约或原始异常。定期分页核对 `uncertain()`，确认后仅补回执。仍无法核实时保持待核对，不再次调用发送函数。
- 需要自行托管回执时，可改用 `job = bridge.claim()` 和 `bridge.receipt(job["id"], job["lease"], result)`。在租约内可原样补交同一回执。低层接口返回的租约只留在可信进程中，不传给外部系统。

## 本地验证

在安装 OpenSSL 的开发环境从仓库根目录运行。测试生成临时证书，使用回环 HTTPS 和独立 CLI 进程，覆盖证书、域名、重定向、输入重放、超限、处理异常和丢失回执。装有 `cryptography` 时还会实际加密和解密片段，检验窗口绑定及失效公钥拒绝。测试不访问企业账号。部署时仍需用审批过的试点数据验证上游字段、服务权限、查重和对账。

```sh
PYTHONPATH=scripts python3 -B -m unittest discover -s scripts/teamops_bridge/tests -v
```

另在已构建后端的仓库根目录执行独立安装验收。使用上文安装的 wheel、JDK 21 和 OpenSSL。脚本以随机凭据在本机启动隔离的 Spring Boot、HTTPS 和 H2，检查会议与日程重放、审批、超时后只读核对、进度回传与个人和团队页面数据一致性。测试中的厂商事件和回执是合成的，不会发送邮件或连接真实 WeTask。

```sh
"$BRIDGE_VENV/bin/python" -I -B scripts/teamops_bridge/tests/verify_installed.py
```
