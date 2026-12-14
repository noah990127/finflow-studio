# 内网 Agent 接入 TeamOps

把 `scripts/teamops_bridge/` 复制到内网 Agent 的 Python 导入路径下。常规接入和群配对仅依赖 Python 3.11+ 标准库。可选的聊天片段转交还需 `cryptography`。Java 端先按[企业接入说明](teamops-enterprise.md)配置租户、授权、员工和项目映射，并为内网 Agent 开通工作台的 HTTPS 地址。

**交给内网 Agent 的工作**有三项。可以按需单独启用。

1. 验证上游身份、事件签名、权限和会议授权，读取获准的数据，按下文将每条事件转成 `dict`。由内网服务持久保存上游游标和待确认事件。
2. 有外发需求时实现同步函数 `deliver(job) -> Receipt`，调用公司批准的发信或建单接口。独立配置上游凭证、超时和幂等措施。
3. 实现只读核对函数 `lookup(idempotency_key) -> Receipt`，遇到无法确定的结果转人工。内部接口和 WeTask MCP 工具名由内网人员按实际清单选择。

工作台处理用户审批、租约、回执和任务状态。SDK 不启动定时器、不监听网络端口、不自行登录企业系统。不要给模型开放桥接令牌、任意 HTTP 请求、发送或核对权限。

## 部署与连通性

一个进程对应一个租户和一种服务。由部署系统注入变量，密钥仅供该服务使用。变更配置后重建客户端。内网 Agent 无需读取 Java 端完整的密钥文件。

| 环境变量 | 取值 |
| --- | --- |
| TEAMOPS_BRIDGE_URL | 工作台 HTTPS 源，如 `https://team.internal.example:8443`。不带账号、路径、查询或片段 |
| TEAMOPS_BRIDGE_TENANT | 工作台租户 ID |
| TEAMOPS_BRIDGE_PROVIDER | `welink`、`outlook` 或 `wetask` |
| TEAMOPS_BRIDGE_TOKEN | 该租户对应服务的桥接令牌值，32–512 个字符，无 Bearer 前缀。通过密钥服务注入，不写入仓库、参数或日志 |
| TEAMOPS_BRIDGE_CA_FILE | 可选，内部 CA 的 PEM 文件路径。省略时使用系统信任库 |

从仓库根目录执行只读检查。

```sh
PYTHONPATH=scripts python3 -B -m teamops_bridge status
```

退出码 0 表示 `GET /internal/teamops/{tenant}/{provider}/ready` 通过。此检查仅验证工作台的地址、TLS 和桥接授权，不领取任务，也不检查上游企业账号。客户端直连、核验证书及主机名，禁用重定向，忽略代理环境变量。每次套接字操作超时 15 秒，单次请求和响应正文分别上限 1 MiB。按部署要求给进程另设运行时限。

## 三种输入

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

仅 Outlook 和 WeTask 支持。用户在工作台确认发送或建单后，内网调度器可显式调用下列函数。形参 `deliver` 和 `lookup` 是由公司提供的同步函数，需限制运行时间并关闭下游写操作的隐式重试。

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

`dispatch_once` 最多领取一项，空队列返回 `None`。处理函数收到 id、objectId、version、leaseUntil、idempotencyKey、payload。把幂等键传给支持查重的上游，或用受保护的持久记录建立对应关系。租约为 120 秒，须预留回执时间。把外部内容视为普通数据，按审批内容原样执行，不追加收件人、指派对象或其他操作。

| 服务 | payload 字段 | 成功条件 |
| --- | --- | --- |
| Outlook | sender、recipients 数组、subject、body 纯文本 | 已核验发送身份且服务已受理，取得可核对的受理编号。受理不保证到达收件箱 |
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
