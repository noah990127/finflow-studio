# 团队通知与自动督办

## 上线和验收

Java 服务启动时按 application.yml 中的 schema-locations 加载 team-events.sql、team-notices.sql 等增量脚本。站内投递不依赖邮件或模型。任务、会议、组织变更与站内收件记录在同一数据库事务中提交。先做整库备份，再在预发布环境执行启动、重启和账号撤权检查。回退应用时保留通知与投递记录，避免恢复旧事件后重复发送邮件。若恢复的备份早于最后一次外发，先禁用邮件，核对供应商日志并设置新的授权起始时间，再恢复外发。

在 backend-java 目录运行 `mvn -Dtest=TeamNoticePolicyTest,TeamNoticeIntegrationTest,TeamProjectSubscriptionsTest,TeamNoticeGatewayTest test`。集成测试使用隔离 H2 数据库，真实创建账号、组织、指派和改派任务，调用定时扫描逻辑，验证重复请求、跨租户及改派后的收件箱。邮件测试只与本机回环 HTTP 和 HTTPS 监听器通信，验证失败后的重试键、进程重建后的续投、通道变更后的抑制以及异常回执。测试不能证明企业服务已接收或邮件已送达。

## 自选项目提醒

管理者从[项目连接](teamops-project-connections.md)订阅本人的站内提醒。三个开关默认关闭，独立于原有任务督办，均不发送邮件。扫描间隔见下方配置。读通知时再次检查项目管理权限，权限丢失后不再显示。

| 开关 | 何时通知 | 点开后 |
| --- | --- | --- |
| 会前简报 | 本人组织并关联的 Outlook 日程，开始前 30 分钟内首次扫描。单次设置优先，取消的日程不触发，同一场改标题不重复提醒 | 项目最新简报 |
| 进度变化 | 订阅后其他人认领、更新、提交、验收等变化，每个项目每人每小时最多一次，无变化不发 | 本项目近 7 天更新的任务 |
| 项目风险 | 首次扫描发现已有阻塞或逾期，随后按新增阻塞或逾期合并提醒 | 本项目风险任务 |

`GET /api/teamops/{tenant}/projects/{projectId}/subscriptions` 返回 `brief`、`progress`、`risk` 和 `version`。向同一路径 POST 这三个布尔值与读取的版本号，另加 `confirmed: true` 和唯一 `requestId`。用户身份取自登录会话。并发修改遇到版本冲突应重新读取，超时重试沿用请求号。新开会前简报要求已启用 Outlook 且有本人工号映射。

## 自动处理规则

已登录成员请求 `GET /api/teamops/{tenant}/notices?page=1&size=30`。每页 1–100 项，返回 items、unread 和 total。可选参数 `unreadOnly=true` 只扫描未读通知。三项都依据当前权限计算。无权访问原任务、项目或会议时，旧通知也不会显示。标记已读用 `POST /api/teamops/{tenant}/notices/read`，JSON 中传入新的 requestId 与通知 id，省略 id 标记全部可读项。重试沿用原 requestId，系统不会把重试之间新增的通知标成已读。

扫描器用 `@teamops` 记录自动事件，只通知仍有权限的账号。每批最多读取 250 个任务，写入前校验任务版本。相同任务、接收目标、截止时间和同一提醒级别只触发一次。阻塞、停滞和待验收按最近更新时间分轮。停机后只补当前适用级别，不追发所有过往级别。临期和逾期优先于停滞提醒，任务提交后改催验收人。无人认领、拒领或申请延期时，提示创建人协调。扫描器不会改变业务状态。

前置任务受阻或逾期且未验收时，若下游任务没有更紧急的临期、逾期提醒，系统会提示下游负责人和有权限的协调人员。提示不含前置任务内容。计划中和执行中项目按最早逾期且尚未完成的里程碑通知项目负责人，同一个逾期时间只提醒一次。

| Spring 配置 | 默认值 | 解释 |
| --- | --- | --- |
| finflow.teamops.zone | Asia/Shanghai | 计算自然日及工作日，数据库使用 UTC |
| finflow.teamops.due-days | 3 | 截止前第 3 天、第 1 天和当天。设为 1 时去重 |
| finflow.teamops.escalation-days | 1,3,7 | 超过期限后立即提醒。满 1 天同步项目负责人及创建人，满 3 天同步所属部门管理者，满 7 天同步授权领导。按 24 小时计 |
| finflow.teamops.stale-days | 2,3,4,5 | P0、P1、P2、P3 无更新工作日阈值。跳过周六日，未接法定假日表 |
| finflow.teamops.blocked-hours | 24 | 阻塞持续时长，通知相关管理者 |
| finflow.teamops.review-hours | 24 | 提交后等待验收时长 |
| finflow.teamops.scan-start-ms | 60000 | 启动后首次扫描延迟 |
| finflow.teamops.scan-ms | 300000 | 扫描调度间隔，同进程不重叠 |

## 经批准后启用邮件

邮件默认关闭。需要企业管理员确认提供商、收件人白名单与开始时间。将配置文件作为只读 Secret 挂载到 Java 容器，权限仅授予服务账号。设置 `FINFLOW_TEAMOPS_MAIL_POLICY` 为**容器内文件路径**，重启生效。密钥、邮箱地址和完整文件都不得提交产品仓库。此通道仅用于未读通用提醒，会议纪要可按[企业桥协议](teamops-bridge.md)单独审批和投递。

### 企业通知网关 v1

内网部署请在 Java 服务设置 `FINFLOW_TEAMOPS_MAIL_REQUIRE_INTERNAL=true`。该开关要求配置文件存在且明确指定内网通道。文件缺失、仅提供旧版字段、版本错误等情况均阻止启动。若要关闭邮件，需要撤销该开关并取消文件配置。企业内部的目录查询、委托登录、邮件系统接口与凭证保存在独立服务中。Java 不加载企业代码，也不需要公司的邮箱密码或 MCP 令牌。

下列内容只展示格式。请在仓库和构建目录外替换所有示例值，并用企业密钥系统注入实际网关凭据。

```json
{
  "version": 1,
  "provider": "internal-https",
  "endpoint": "https://mail.corp.example/v1/notifications",
  "apiKey": "<由密钥管理系统注入的独立凭据>",
  "from": "notice@corp.example",
  "workspaceUrl": "https://studio.corp.example/#/team",
  "tenants": {
    "tenant-id": {
      "approvedSince": "2026-01-01T00:00:00Z",
      "recipients": {"employee-a": "employee-a@corp.example"}
    }
  }
}
```

- 文件最大 4 MiB，禁止多余字段、重复键及尾随数据。凭据为 32 至 512 个英文字母、数字、下划线或短横线。工作台 HTTPS 地址禁止账号、密码和查询串，片段可省略或为 `#/team`。
- 网关使用固定 HTTPS 路径 `/v1/notifications`，可指定端口，禁止账号、密码、查询串或片段。证书必须匹配主机名，由 Java 所信任的 CA 签发。请求直连，不跟随重定向。每次建立连接时校验最终目标，只允许 IPv4 私网、IPv6 ULA 或回环地址。容器内的回环地址只指该容器。请在网络层再限制允许访问的主机与端口。
- 请求为 `POST`，使用 `Authorization: Bearer <apiKey>` 与 `Idempotency-Key: teamops/<通知编号>`。JSON 正文只包含整数 `version`（值为 1）、`template`（值为 `unread-v1`）、`from`、单一地址字符串 `to`、`subject` 和 `text`。只发送固定标题、通用提示及工作台地址。网关应拒绝未授权模板、发件人、收件人及站点，禁止记录请求头和正文。
- 企业网关要先持久化幂等键与内容摘要，至少 24 小时内同键同内容仅允许受理一次。并发重放要返回首次受理的编号，同键异内容禁止发件。若下游超时且状态未知，先核对回执，不得直接重发。
- 网关成功受理后返回 HTTP 200 或 202 及 `Content-Type: application/json`。响应上限 4096 字节，格式严格为 `{"version":1,"id":"mail_42","idempotencyKey":"teamops/<通知编号>"}`。编号仅含英文字母、数字、下划线和短横线，长度 1 至 128。必须原样回显请求的幂等键。成功响应里缺失或不匹配的回执转为 `UNCERTAIN` 并留待人工核对。

切换网关前，停止所有实例的旧投递进程，核对在途回执后再统一变更配置。通道变化或网关 URL 变化会抑制旧队列，单独轮换密钥不会改变幂等键。共享网关 URL 的后端必须共享幂等记录。历史发送状态未知时，禁止通过删除交付记录重新触发邮件。

### 保留既有 Resend 部署

仅原有四个根字段的配置文件沿用旧版行为。新增内网部署请使用上面的 v1 网关。配置项如下。

| JSON 字段 | 含义 |
| --- | --- |
| apiKey | Resend 发信专用密钥，按最小权限创建 |
| from | 已验证发件域的邮箱地址，不能含显示名 |
| workspaceUrl | 工作台的 HTTPS 地址，含 #/team，禁止内嵌凭证 |
| tenants | 以真实租户 UUID 为键的对象 |
| tenants.<租户>.approvedSince | 管理员批准的 UTC 起始时间，ISO 8601 格式 |
| tenants.<租户>.recipients | 以既有账号 username 为键，以已核对的企业邮箱为值的对象 |

仅对获准时间之后、仍未读的白名单通知启用邮件。每次发送前重新核验租户、账号启用状态、可见性以及邮件内容摘要。外发只含通用提示和工作台链接，无任务、会议、人员或组织明细。发件人、收件邮箱、链接或授权时间变化会抑制旧队列。撤销配置后须重启所有实例，正在发送的邮件不能召回。旧 Java 扩展 `TeamNoticeMailProvider` 只在旧策略下生效，迁移时将企业逻辑移到独立网关。

## 观测与处置

默认启动后 30 秒开始检查，每 15 秒调度一次，每租户每轮最多生成 100 条、投递 25 条。对应配置为 finflow.teamops.mail-start-ms 和 finflow.teamops.mail-ms。邮件队列以租户和通知编号唯一定位。状态 SENDING 使用 120 秒租约，进程中止后自动续取。网络异常、HTTP 408、409、429、5xx 使用相同 Idempotency-Key 退避重试，等待 1、2、4、8 分钟，最多 5 次。超过 23 小时的记录停止自动重放。数据库记录模板版本、收件账号、内容摘要、状态、尝试次数、结果码、供应商接受编号和时间。没有接入最终投递回执。

由运维在受控数据库会话使用参数绑定按租户查看积压与失败，勿作为面向模型的查询工具。

```sql
select state, count(*), min(created_at), max(attempts)
from team_mail_delivery
where tenant_id = :tenant
group by state;
```

- ACCEPTED 表示供应商已返回受理编号，最终投递状态需向供应商查证。
- SUPPRESSED 表示已读、授权失效或配置变化，禁止自动补发。
- FAILED 和 UNCERTAIN 都会写入错误日志，需接入部署环境的日志告警。按通知编号及供应商记录人工核对，禁止直接清表或批量重置。未确认是否已发出时保留站内通知。
- 停用邮件后，站内通知与定时督办继续运行。数据库需按组织留存制度备份和清理历史记录。

## 本次验证记录

2026-12-14 使用 JDK 21、Maven 3.9.11 独立构建后端副本，H2 PostgreSQL 模式下 2 项策略测试和 4 项集成测试全部通过。将副本中 TeamNoticeIntegrationTest 的测试连接改为本机临时 PostgreSQL 17.5 数据库，在隔离实例重跑 4 项集成测试全部通过，随后关闭临时实例。仅面向空测试库运行，避免 schema.sql 修改已有表。

跨批测试创建 251 个真实指派任务，重复扫描后断言 502 条未读通知，核对第 6 页尾数、批量标记已读和重放旧请求后保留新提醒。另验证前置任务逾期、多个里程碑合并提醒、进程中断后过期租约恢复，以及撤权后收件箱过滤。此批量用例未覆盖多用户同时在线的负载上限。
