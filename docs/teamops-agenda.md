# WeLink 转写与 Outlook 日程接入

公司内网适配器通过获准的原生接口取得会议数据，转换成以下 JSON，再推送到 TeamOps。适配器负责厂商鉴权、校验通知来源、展开周期会议、检查转写处理许可、保存同步游标和重试。Java 后端不主动读取企业邮箱、日历、录音或转写。先核对[租户及人员配置](teamops-policy.md)，服务令牌须与租户和来源同时匹配。

两个内部接口均使用 HTTPS POST、`Content-Type: application/json` 和 `Authorization: Bearer <本租户的服务令牌>`。禁止公网访问、日志记录正文或将令牌传给前端。每个服务在同一租户内用稳定、区分大小写的单次实例 ID 作 `externalId`，长度 1–512，不含控制字符或首尾空白。周期会议每一场均须有独立 ID，调整时间后仍沿用原 ID。时间使用带时区偏移的 ISO 8601 字符串，`timeZone` 另传原会议的 IANA 时区（最长 64 字符）。Windows 时区名由内网适配器转换。

## Outlook 日程

`POST /internal/teamops/{tenant}/outlook/calendar` 使用 `outlookToken`。适配器只传日程所需信息，省略邀请正文、其他参与者、入会链接和附件。

```json
{
  "externalId": "series-7/instance-03",
  "seriesId": "series-7",
  "organizerEmployeeId": "E-1001",
  "version": 1,
  "cancelled": false,
  "title": "研发例会",
  "startsAt": "2026-12-15T09:00:00+08:00",
  "endsAt": "2026-12-15T10:00:00+08:00",
  "timeZone": "Asia/Shanghai"
}
```

标题为 1–200 字，结束时间须晚于开始时间。成功返回 `{"version":1,"cancelled":false,"replayed":false}`。更新时提交完整日程，版本递增。版本是每个实例单调递增的正整数，最大为 9223372036854775807。若上游只提供不透明的变更标记，适配器须核对当前状态并持久化标记与版本的关系，避免乱序通知导致回退。

周期会议可附同一系列共用的稳定 `seriesId`，校验要求与 `externalId` 相同。临时会议省略该字段。日程版本更新时可补上此前未知的系列 ID，已经记录的系列 ID 不能变更。更新或取消时省略该字段会保留已知系列。

取消时传下面四个字段，也可以保留 `seriesId`。系统清空标题和时间，保留实例 ID、组织者和版本。取消先于首次同步到达也会生效。再次启用须使用更高版本。已导入的历史纪要保持原状。

```json
{
  "externalId": "series-7/instance-03",
  "organizerEmployeeId": "E-1001",
  "version": 2,
  "cancelled": true
}
```

## 日程关联项目

主持人登录后，在 Outlook 日程选择一次会议或整个系列，关联本人管理的项目。设置只保存在 TeamOps，不会改动 Outlook 邀请。**本次会议的选择优先于系列设置**。清除本次关联就恢复系列设置，清除系列关联仍保留其他场次各自的选择。系列设置也适用于之后同步的新场次。

### 从项目查找和解除关联

在[项目连接](teamops-project-connections.md)中操作，前缀为 `/api/teamops/{tenant}/projects/{projectId}/calendar-bindings`。所有操作按登录人、当前员工映射及项目管理权限检查。以下两个列表都从第 1 页开始，每页 20 条，返回 `items` 和 `more`。

- `GET ?page=1` 列出该项目的绑定。每条返回 `kind`、`targetId`、`version`、`title`、`nextAt`。单独改绑的场次不计入原系列下次时间。没有后续场次时仍可解除。
- `GET /options?page=1&search=预算` 搜索本人未结束、未取消的日程，标题按字面匹配，最多 200 字。每条返回下文定义的 `event` 以及 `instanceBound`、`seriesBound`。从项目选择时只新增空闲层级。要覆盖已有绑定，请去「会议」页核对。
- 新增沿用下文的 `POST /api/teamops/{tenant}/calendar-binding`。解除时向项目路径下的 `/clear` POST 列表中的 `kind`、`targetId`、`version`，另加 `confirmed: true` 与唯一 `requestId`。即便日程已取消也可按绑定版本解除。重复请求沿用原请求号。

### 从会议页管理关联

先读取 `GET /api/teamops/{tenant}/agenda`。每条 `upcoming` 除标题、起止时间和时区外，还包括以下字段。

| 字段 | 用途 |
| --- | --- |
| `externalId`、`version` | 单次会议 ID 和 Outlook 日程版本 |
| `seriesId` | 周期系列 ID，无系列时为空字符串 |
| `binding` | 当前生效的关联层级，值为 `INSTANCE`、`SERIES` 或空字符串 |
| `projectId` | 当前生效的本地项目 ID，未关联或已失去管理权限时为空字符串 |
| `instanceVersion`、`seriesVersion` | 两个层级独立的关联版本，初始为 0，清除后继续递增 |

用登录会话调用 `POST /api/teamops/{tenant}/calendar-binding`。例如将上方第 3 场所属的整个系列关联到项目，假设尚未设置过系列关联。

```json
{
  "externalId": "series-7/instance-03",
  "calendarVersion": 1,
  "kind": "SERIES",
  "projectId": "<本地项目ID>",
  "version": 0,
  "requestId": "18a6d896-94af-4eb8-950e-89690d0a624f",
  "confirmed": true
}
```

- `calendarVersion` 取所选日程的 `version`。只改本场时使用 `kind=INSTANCE` 和 `instanceVersion`，改整个系列时使用 `kind=SERIES` 和 `seriesVersion`。临时会议只能选择本场。服务端根据日程查询系列 ID。
- `projectId` 传空字符串表示清除该层级。成功返回更新后的本场日程。每次新操作使用新 `requestId`，网络失败时复用相同请求。版本过期返回 409，刷新后重新核对。
- 只有日程组织者本人可以变更关联。项目管理权被撤销时，日程仍会返回原关联层级和版本，方便本人清除或改选。新转写会被拒绝，直到主持人修正关联。系统不会自动改用另一个项目。

## WeLink 转写

`POST /internal/teamops/{tenant}/welink/meetings` 使用 `welinkToken`。以下示例关联上方版本 1 的日程，应在该日程未取消时发送。

```json
{
  "externalId": "welink-7/instance-03",
  "hostEmployeeId": "E-1001",
  "participantEmployeeIds": ["E-1002"],
  "title": "研发例会",
  "agenda": "核对计划",
  "transcript": "第一项议程结束。\n行动项：请张明明天16:30前提交周报。",
  "verifiedHostLines": [2],
  "heldAt": "2026-12-15T09:03:00+08:00",
  "timeZone": "Asia/Shanghai",
  "consent": true,
  "calendarId": "series-7/instance-03"
}
```

- `consent: true` 表示企业侧已确认本次转写的处理授权。适配器须独立校验权限，禁止自动为未获许可的会议补上此值。标题为 1–200 字，纯文本转写为 1–100000 字，可选议程最多 4000 字，均不得含 NUL。
- 主持人和参会人只接受企业员工 ID，由部署配置映射到本地账号。必填的参会人列表最多 1000 人，不能重复，无发布对象时可传空列表。有未映射或超出授权范围的人员时，整次导入失败。主持人必须具备对应范围的管理权。
- 可选 `calendarId` 必须与同租户、同主持人已同步且未取消的 Outlook 实例 ID 完全相同。一个日程最多关联一次。无法可靠确定关联时省略，系统不会按标题、时间或姓名猜测。
- 若日程已关联项目，首次导入自动采用该项目和项目所属部门。适配器可省略 `projectId` 和 `unitId`，显式指定的值与关联冲突时返回 409。没有日程或日程未关联项目时，仍可显式传 TeamOps 的项目和部门 ID，均省略时按组织范围鉴权。导入成功后，后续改绑、清除或取消日程都不会迁移会议和任务。原请求重放仍按原项目复核权限。
- 返回示例为 `{"meetingId":"本地会议ID","status":"DRAFT","replayed":false,"assignedCount":0}`。导入始终使用本地规则，根据实际开会时刻和原始时区计算相对期限。纪要保持主持人私有草稿，发布和外发均需后续确认。事件记录保存请求摘要，转写沿用[会议存储与权限](teamops-meetings.md)。

### 主持人自动派单

`verifiedHostLines` 可选，表示**公司适配器已核实由主持人本人说出的完整行**。必须使用 WeLink 提供的可信发言人身份，与 `hostEmployeeId` 按稳定员工 ID 精确匹配。不得根据转写中的姓名、发言人前缀或自述推断。多人混合在同一行、身份不明、行号与原文可能错位时，省略存疑行。无可靠元数据时不传此字段。

以发出的 `transcript` 原文为准，首行编号为 1。按 Java `\\R` 切分，CRLF 算一次换行，空行占编号。每个行号必须是指向非空行的 JSON 正整数，不可重复，最多 5000 条。适配器应在生成原文后完成行号对齐，并将整份请求原样保留供重试。

只有主持人事先在对应组织、部门或项目范围启用规则，且实际开会时间在授权后，才会在首次导入时检查这些行。负责人须为映射明确的参会人。满足派单规则的明确指令进入任务流程，相关任务可包含原文片段。其余内容保留在草稿供核对。派单不会发布整份纪要。`assignedCount` 为本次会议已有的自动派单数。重放不会补派，事后更改原文或行号返回 409。

## 查询与重试

登录用户调用 `GET /api/teamops/{tenant}/agenda`。只返回本人组织的未结束日程和本人主持的导入记录。日程按开始时间列出最近 50 场，导入记录取最新 50 条后复核当前管理范围。没有映射或未启用对应服务时该列表为空。结果不包含参会名单和转写。可用 `meetingId` 在现有会议页打开详情，详情仍会重新鉴权。

```json
{
  "upcoming": [],
  "imports": [{
    "externalId": "welink-7/instance-03",
    "title": "研发例会",
    "heldAt": "2026-12-15T01:03:00Z",
    "timeZone": "Asia/Shanghai",
    "calendarId": "series-7/instance-03",
    "meetingId": "本地会议ID",
    "status": "DRAFT",
    "assignedCount": 0
  }]
}
```

| 结果 | 适配器处理 |
| --- | --- |
| 200 | 保存回执再推进游标。相同内容重复投递返回 `replayed: true` 和当前状态，已发布的会议返回 `CONFIRMED`。 |
| 400 | 核对必填字段、文本长度、时区、日期及授权标记。 |
| 403 | 核对租户、令牌、员工映射、成员状态、权限及日程归属。缺少关联日程时先同步该日程。 |
| 409 | 已见更高日程版本、同版本内容不同、实例已关联或转写与既有导入冲突。核对源数据，勿换 ID 强行重建。 |
| 429、服务故障或超时 | 退避后原样重试，保留原实例 ID、版本、参会人顺序及所有原字段。 |

在 `backend-java` 目录执行 `mvn -Dtest=EnterpriseAgendaTest test` 可用本机 HTTP 及 H2 验证并发重放、跨租户隔离、撤权、变更、取消、发言行号和草稿可见性。该测试不连接公司服务。
