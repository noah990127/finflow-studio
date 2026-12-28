# 给内网 Agent 的实施任务

首次迁出私有改动与后续升级以[内网迁移和验收任务](teamops-site-agent.md)为入口。本文补充各业务场景的上游授权要求。

## 优先确认 WeLink 部署方式

本机 WeLink CLI 需使用[个人设备通道](teamops-devices.md)。先按[安装指南](teamops-device-install.md)联通员工电脑，再依据[本机连接器协议](../local-agent/CONNECTOR.md)把公司的实际 CLI 参数和返回字段转换到约定格式。不要把 WeLink CLI 装进 Java、Worker 或远程浏览器容器。不要向员工电脑下发组织桥接令牌。以下企业级接入步骤仅适用于经授权的独立服务。两种来源的身份保证不同，同一次会议只选择一种路径。

在企业内网从 `codex/teamops` 的已验收提交创建受控部署版本。复用现有 [TeamOps 工作台](teamops.md)、[企业接口](teamops-enterprise.md)和 [Python SDK](teamops-bridge.md)。在内网仓库实现厂商适配器、调度和监控。所有企业凭据和原始接口样本留在内网。仅用获准的测试组织、受控邮箱、测试群和试点项目联调。

## 先确定入口和可信身份

1. 根据[部署策略](teamops-policy.md)建立租户、项目、成员和稳定工号映射，核对主持人、参会人、项目经理、群管理员和验收人。服务端启用所需的独立令牌。企业账号或工号改绑时停用旧映射并复核既有会议、群和任务权限。
2. 用户经受信 HTTPS 访问 Web，按需添加桌面入口。只给企业适配器开放专用内网 HTTPS 网关的 `/internal/teamops/`，用来源限制和独立认证隔离不同租户及服务。屏蔽报文和含身份的查询参数日志。浏览器不持有桥接密钥。验证网关证书、时间同步、网络隔离、数据库备份及恢复。
3. 每种服务使用单独的进程身份。按 SDK 文档从受管密钥服务注入环境，运行 `PYTHONPATH=scripts python3 -B -m teamops_bridge status`。通过只表明到 TeamOps 的通路及鉴权有效。逐项核验企业端实际可用的接口和访问权限，记录厂商版本、字段、失败码、配额、回调验签与撤权机制。

## 按数据源开发

| 顺序 | 需要实现的企业侧工作 | 已有接收端 |
| --- | --- | --- |
| 1 · Outlook 日历 | 通过批准的日历接口收取试点主持人的新增、变更和取消。给每次实例一个稳定 ID，周期另存稳定系列 ID。为事件生成可重放、单调递增的版本，准确传送时区。不要读取收件箱 | [sync_calendar 和关联规则](teamops-agenda.md) |
| 2 · WeLink 会议 | 从获准的会后事件取得转写和真实发言人工号。核验授权、主持人、参会人和日程实例对应关系。按发言人拆段，使用 transcript_fields 同时生成原文和行号。无法核验发言人时只生成草稿。非日历临时会议传核准的项目与所属部门。不确定归属时进入人工分流，禁止猜测项目 | [import_meeting](teamops-bridge.md) |
| 3 · 项目群 | 机器人提供私密的群配对与显式分享入口。校验签名、重放时间窗、实际工号、群 ID、管理员身份与分享意图。只处理用户选中的内容，不监听整群，不读聊天数据库，不让模型接触未确认原文。聊天合规未通过就保持关闭 | [pair_group 和 share_chat](teamops-chat.md) |
| 4 · Outlook 外发 | 仅在身份拥有批准的代发或发信权限时，用已确认的 sender、recipients、subject 和纯文本 body 发送。建立可查证的作业键到邮件 ID 的映射，保留收件回执。若仅获受理且无法查证是否发送，则进入待核对 | [dispatch_once 和 reconcile](teamops-bridge.md) |
| 5 · WeTask | 先执行 [MCP 工具清单检查](teamops-enterprise.md#获取-wetask-工具清单)，按真实 schema 固定允许的工具、参数和项目。先读后写。企业项目以正式指派为建单授权，核实派单人身份后建单，并以员工本人委托列出全部待办。按任务顺序处理经核验的负责人动作。缺少可信操作人或顺序时停止自动回传 | [自动建单、个人待办](teamops-wetask-automation.md)、[个人工单办理及 AI 成果提交](teamops-wetask-personal.md)与[进度、冲突](teamops-progress.md) |

**每个外部任务只设一条自动写入路径。** 个人项目的 [任务 CLI](task-cli.md) 和团队项目使用不同的 ID 与授权。保留个人界面读取工作的能力，同一目标不要再配置个人项目自动写入。团队里本地更新的数值、状态和版本可从 WeTask links 获取。只对经批准的字段制定映射，按来源、上游版本和本地版本消除回声。不得把个人聊天、草稿、附件、内部意见或会议原文作为进度同步。外部完成至多进入待验收。

## 调度、观测和恢复

- 持久化加密游标、消重键、来源版本和结果。先验签，再执行。只在确认落库后推进游标。相同事件 ID 重试必须携带同一份请求。回调不支持时，按上游可用的增量接口拉取，定期以稳定分页核对。未知能力直接写入缺口清单并关闭对应开关。
- 领取审批作业后按 job.idempotencyKey 查重，保留租约回执时间。禁止下游 SDK 隐式重复写入。超时、进程退出或回执丢失时按键查证，无法证明结果则保持待核对。对失败作业按审批状态逐条恢复。撤权时停调度，检查已领取作业，轮换令牌并重启对应进程。
- 分租户监测事件延时、最后成功时间、未匹配人员、版本冲突、过期租约、待核对积压和权限拒绝。报警使用作业编号与计数。对日志、游标存储、备份和异常队列应用相同的访问、加密与留存策略。

## 在隔离环境复验仓库

要求 Java 21、Maven、Node 与锁文件兼容、Python 3.11+。浏览器验收需要 Playwright 和 Chromium，加密分享还需 cryptography。只读 MCP 测试还需 `mcp==2.1.1`、httpx、uvicorn 和 openssl。请使用独立的 Python 环境，避免影响现有 Worker。若导入 `mcp.server.MCPServer` 失败，先检查当前解释器的 SDK 版本。本次验证中 1.29.0 缺少该接口。PostgreSQL 验收以普通用户在 PATH 中提供 initdb 和 pg_ctl。

```sh
(cd backend-java && mvn -Dtest='Enterprise*Test,Team*Test' package)
(cd frontend && npm ci && node --test tests/*.test.mjs && npm run build)
PYTHONPATH=scripts python3 -B -m unittest discover -s scripts/teamops_bridge/tests -v
python3 -B -m unittest discover -s scripts/tests -v
python3 -B scripts/verify-teamops-postgres.py
python3 -B scripts/verify-teamops-enterprise.py
python3 -B scripts/verify-teamops-handoff.py --chat
python3 -B scripts/verify-teamops-native.py
python3 -B scripts/verify-teamops-decisions.py
python3 -B scripts/verify-teamops-decisions.py --unavailable-model
python3 -B scripts/verify-teamops-hierarchy.py --isolated --members 1000
```

企业接口及工作台脚本使用本机回环地址、隔离数据库和合成输入，不调用实际企业服务。使用已有浏览器可追加 `--chromium /path/to/chromium`。

## 实施前核对

参考[今日重点与验收手册](teamops-today.md)核对新增表、内网模型和决策审批边界。决策草案复用[站点模型](teamops-model-configuration.md)，已有的 `FINFLOW_TEAMOPS_DECISION_MODEL_BASE_URL` 继续限制授权地址。使用已批准的 HTTPS 推理端点，实际处理问题、标题和验收标准前请验证脱敏效果和模型服务的日志、留存及出网策略。 `--unavailable-model` 只验证不可用时能否继续手动操作。

## 内网实测通过条件

- 同一周期两场会绑定一个项目，第二场临时覆盖，取消覆盖可恢复原设置。更改绑定不迁移历史任务。日程取消、串租户和失权会阻止错误导入。
- 领导授权后在会上明确指派一名唯一的在场成员。重放同一事件只产生一条待认领任务。没授权、同名、提问、撤回和未核实发言均不自动派单。成员仅凭任务无法打开整份私人纪要。
- 两个真实账号同时在线。成员认领，转交一段已获准的群消息，检查遮盖和项目范围后写入 65% 进展。领导看板同步，阻塞求助、领导反馈、本人恢复、提交、退回、再次提交、独立验收全程留痕。解绑群后临时密文不可领取。
- 使用获准的真实服务验证一次纪要外发与一次 WeTask 建单。模拟响应丢失、重放、撤权和重启。给出外部平台只读复查的实际条数、收件人范围、最终状态、延迟分布和报警记录。确认没有重复邮件、重复任务或同步循环。
- 在目标资源上测试预期峰值并发，观察轮询、租户写锁、连接池、外部限流和恢复时间。账号数量验收不能代替并发测试。先灰度单个项目，记录派单准确率、漏派、改派、撤回、待核对原因和对成员的打扰次数，再由负责人决定扩围。
