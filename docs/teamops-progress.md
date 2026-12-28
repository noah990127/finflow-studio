# WeTask 进度回传与对账

负责人在 WeTask 更新一次，Databuddy 将同一条进展写入任务历史、待办和领导看板。企业内网适配器须能读取经核验的操作人、项目、任务 ID 和有序变更记录。本文描述 Databuddy 的接收协议。企业 MCP 的工具名、字段、权限和事件顺序仍需按[企业接入说明](teamops-enterprise.md)在内网确认。

## 绑定项目

管理员先按[企业连接策略](teamops-policy.md)配置固定映射或授权可选目标。项目负责人及其他有项目管理权限的人员可在[项目连接](teamops-project-connections.md)绑定一次，后续发布和手工关联都会核对该目标。绑定本身不会创建或批量发布任务。

使用登录会话访问 `/api/teamops/{tenant}/projects/{projectId}/wetask-binding`。读写均要求项目在当前用户的 `managedProjects` 内。

- GET 返回 `enabled`、`editable`、`reason`、`source`、`projectKey`、`projectName`、`version` 和 `options`。来源 `STATIC` 表示管理员固定，`SELECTED` 表示项目内选择，`NONE` 表示无可用绑定。每个选项包含 `projectKey` 和 `projectName`。原目标被撤权后，`SELECTED` 仍保留，键和名称置空。请按 `reason` 提示处理。
- 仅在 `editable` 为真时，向同一路径 POST `{"projectKey":"P01","version":0,"confirmed":true,"requestId":"bind-01"}`。选择或更换时使用选项中的键，解除时传空串。使用 GET 返回的**绑定版本**，首次为 0，每次修改递增，解除后继续计数。成功返回最新状态，并记录 `wetask_binding` 审计事件。
- 未授权的目标返回 HTTP 403。版本过期、目标已占用或有排队、派送中、结果待核对的派单时，修改会返回 HTTP 409。已有任务关联时，须先验收通过或取消相关任务才能更换或解除绑定。历史关联保留原项目键。

## 关联单个任务

- 启用[企业项目模式](teamops-wetask-workspace.md)后，项目内正式指派会自动请求建单，收到成功回执即建立关联。对于旧模式或已有的未投递任务，可由有管理权限的人员在任务详情核对项目、负责人和外部任务编号，选择「关联已有任务」并确认。手动关联不发起远程建单，服务端也不会向企业查询编号。
- 每个组织内，本地任务与 WeTask 编号一一对应。仅允许已指派且处于待认领、执行中、受阻或退回修改状态的任务关联，且项目和当前负责人都有配置映射。若已排队、派送中、结果待核对或已发送，须先核查原派单。
- 任务详情的 `GET /api/teamops/{tenant}/tasks/{id}/external-progress` 使用登录会话和当前任务权限。返回 `linked`、`canLink`、`externalId`、`projectKey`、`linkedAt`、`syncedAt`、`sourceVersion`、`lastAction`、`needsReconciliation`。未回传时回传时间和源版本为空。关联有效时另有当前工作台版本 `taskVersion` 及来源 `source`，来源与内部对账接口的判断一致。
- `canLink` 为真时，向同一路径 POST `{"externalId":"WT-18","projectKey":"P01","version":4,"confirmed":true,"requestId":"link-01"}`。此处使用任务详情的**本地任务版本**，并原样传回 GET 显示的项目键。旧客户端仅在固定映射下可省略 `projectKey`。项目内选择的目标若缺少键或键已变化，返回 HTTP 409，须刷新后重新核对。

上述两种 POST 每次操作都使用新的 `requestId`。若未收到响应，重试时保留原编号和全部请求内容。

## 看懂任务详情里的 WeTask 状态

| 显示 | 依据与处理 |
| --- | --- |
| 已关联 | 已记录工单编号，尚无生效的 WeTask 回传 |
| 已回传 | 当前工作台版本由 WeTask 回传生成。可展开查看回传时间及操作 |
| 工作台有更新 | 上次回传后，工作台又有操作。提醒和验收也可能改变版本。需要确认远端结果时，请核对 WeTask 工单 |
| 待核对 | 项目、人员映射或权限已变化，请联系管理员核对关联 |
| 状态待刷新、来源待核对 | 版本不一致或缺少来源信息。刷新后仍无法确认时，请对照双方记录 |

`syncedAt` 只记录最近一次已应用的 WeTask 事件。页面无法据此确认适配器仍在线、远端没有更新或工作台已成功写回 WeTask。

## 内网适配器

两个内部接口均要求当前租户独立的 WeTask 服务令牌，使用 `Authorization: Bearer <token>`。只向受控的内网服务开放，使用 TLS。个人登录 cookie、其他服务或其他租户令牌无效。适配器须核验上游来源、真实操作人和任务归属，不能用姓名、默认账号或收件人替代操作人。

1. 从 `GET /internal/teamops/{tenant}/wetask/links?size=100` 获取绑定。每个 `items` 元素包含 `taskId`、`externalId`、`employeeId`、`projectKey`、关联时间 `linkedAt`、本地 `version`、本地 `status`、上次应用的 `sourceVersion` 和 `needsReconciliation`。将 `nextAfter` 编码后作为下一页的 `after` 参数，空串表示本轮完成。每页 1 到 200 条。分页按本地任务 ID 排序，定期从头重扫，以覆盖扫描中新增的关联。
2. 按外部任务编号查询或消费已验证的变更事件。核对实际项目、当前负责人和实际操作人的员工 ID。新建任务从外部建单版本开始核查，覆盖建单至收到回执期间的变化。手动关联应先确认两端基线，避免把历史动作当成新进展。`linkedAt` 是本地记录关联的时间，不能替代源版本。对同一任务逐条按源版本升序发送。若只有快照，无法确认动作、先后顺序或提交依据，交给管理员核对，不推测认领、解除阻塞或免交原因。
3. 向 `POST /internal/teamops/{tenant}/wetask/progress` 提交 JSON。下面的例子假定该负责人已经认领任务，本地版本为 5。

```json
{
  "eventId": "WT-18/42",
  "externalId": "WT-18",
  "employeeId": "E01",
  "projectKey": "P01",
  "sourceVersion": 42,
  "version": 5,
  "action": "PROGRESS",
  "progress": 75,
  "note": "已核对三个批次",
  "nextStep": "核对第四批次"
}
```

`eventId` 在租户内唯一，`externalId` 为已关联的 WeTask 任务编号。两者均须匹配 `[a-zA-Z0-9_:.@/-]{1,160}`。`sourceVersion` 是每个外部任务严格递增的正整数，`version` 是对账时读取的本地任务版本。两者不能互换。文本上限 2,000 字，成果链接上限 1,800 字。可附 `nextStep` 和带时区的 ISO 8601 时间 `eta`。

| 外部业务动作 | action | 必填内容与处理结果 |
| --- | --- | --- |
| 负责人认领 | CLAIM | 待认领进入执行中 |
| 更新进展 | PROGRESS | 填写说明 `note` 和整数百分比 `progress`，100% 仍须提交验收 |
| 报告阻塞 | BLOCK | 填写原因 `reason` |
| 解除阻塞 | RESUME | 受阻进入执行中 |
| 提交完成 | SUBMIT | 填写 `note`，附 HTTP(S) 成果链接 `evidenceUrl` 或真实免交原因 `noEvidenceReason` |

外部完成只进入待验收。原任务的前置依赖、子任务和独立验收规则保持有效。验收通过、退回、改派与取消由本地有权人员处理。

## 避免进度重复回写

仅当当前项目、员工映射、负责人和权限仍与关联相符时，`links` 条目额外返回本地百分比 `progress`、任务更新时间 `updatedAt` 和当前版本来源 `source`。接口不返回进展说明、阻塞原因或交付链接。发现 `needsReconciliation: true` 时省略这三个字段，适配器应暂停该任务的读写并核对关联。

- `WETASK` 表示当前本地版本就是最近应用的外部事件所生成的版本。跳过对这一版本的反向写入。
- `LOCAL` 表示尚未收到外部事件，或该事件之后发生过本地操作。提醒、验收等操作也能改变版本。只有企业明确授权写入、两端状态已核实且百分比确实变化时，内网适配器才应更新 WeTask。按任务和本地版本保存已处理记录，过滤自身回执，遇到并发变化先对账。

例如，WeTask 回传 45% 后，对账项为 `progress: 45`、`source: "WETASK"`。负责人在工作台更新至 65% 后，同一项为 `progress: 65`、`source: "LOCAL"`，不带本地备注。此接口只提供对账数据，是否能写入 WeTask 取决于企业接口和授权。

## 恢复与排查

成功响应形如 `{"outcome":"APPLIED","taskId":"…","version":6,"status":"IN_PROGRESS","sourceVersion":42}`。只有 `APPLIED` 会新增活动、通知和任务版本。超时后原样重试。同一已确认事件返回 `DUPLICATE`，新事件的源版本不高于已应用版本则返回 `STALE`。两种情况均返回当前任务状态和已应用的最新源版本。重复与过期回执不会刷新上次成功回传时间。

- HTTP 400 时检查字段、状态动作、交付链接和说明。HTTP 403 时核对服务授权、组织、项目、操作人、账号状态、任务可见范围和当前动作权限。
- HTTP 409 表示本地版本变化、同一已确认事件编号的内容发生变化，或业务规则阻止操作。重新读取关联和两端状态，核查本地改动。不要盲目覆盖版本或换编号重放。未应用且未确认的请求可在核实后更正重试。
- 若 `needsReconciliation` 为真，暂停该项回传，检查连接配置、项目映射、人员权限和改派记录。该标记反映当前本地绑定能否匹配，不能检测远程断网或尚未送达的变更。适配器需保留待重试事件及最后成功的检查点，并单独监控拉取失败。

在 `backend-java` 下执行 `mvn -Dtest=EnterpriseProgressTest test` 可用本地 H2 验证授权、关联、乱序、重放、冲突和独立验收。测试不访问企业系统。
