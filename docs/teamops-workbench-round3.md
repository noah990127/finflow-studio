# 第三轮 · 把个人草稿接到团队日常工作里

> 本页保留第三轮实测结果。后续已增加 [Office 原件实时共编与关闭网页后的桌面提醒](teamops-workbench-round4.md)，新部署以第四轮说明为准。

基线是 `codex/teamops` 上的 `0bfeeea`，本轮功能提交为 `8cef7365bd18bf4388e6fc80434d35d4079a57be`。请拉取包含本页的更新版本。本文说明产品变化和本地测试。内网升级请直接执行[内网 Agent 任务书](teamops-workbench-agent.md)，逐项记录[32 项能力](teamops-workbench-readiness.md)的实际状态。不得把本地测试填为公司环境通过。

## 从一次工作开始

| 工作 | 用户只需做什么 | 如何判断已完成 |
| --- | --- | --- |
| 个人整理资料 | 在个人目标框或「场景起草」主动粘贴截图，拖入其他资料，选择场景和可选成果格式 | 上传并提交成功后可关网页。返回个人工作台点「查看结果」。失败也有提醒，可以核对后重试。正在起草和已交付的状态分开 |
| 交一组成果 | 依次勾选 Word、Excel、PPT、PDF 中的所需格式 | 全部生成后才发布，逐份预览、下载或取 ZIP。第一份的文字可进入画布。没有勾选时保留按任务选择格式的行为 |
| 请人评审 | 保存画布，划选一段，点「@ 评审」。可先请私人 AI 成员评审，再选同项目同事 | 同事在个人待办回复，作者收到反馈。本人决定是否追加到同版草稿、保存新版。评审不授予整篇文档、原始资料或个人对话权限 |
| 接领导交办 | 本人在个人待办按项目开启「认领后自动准备草稿」，以后照常认领任务 | 新认领且匹配明确的任务由 AI 起草，待本人审核提交。需要额外资料、外部操作或匹配不明确的留给本人，显示原因。独立 WeTask 待办使用原有的单独授权 |
| 跟进例会 | 主持人从「今日」或「会议」打开本机导入的私有草稿，再核对行动项和纪要 | 已发布且符合条件的纪要会出现邮件提醒。忽略只针对当前版本。未知回执优先对账，不自动重发。打开建议不会向上游写入 |
| 改进团队流程 | 负责人从「今日 → 查看简报 → AI 成效」查看退回任务和标准流程版本 | 退回可回到原任务，按版本区分带入和复制。成员可选自己在任务期间用过的版本反馈。少于三位不同反馈者不展示该版本的节时、修改率和重做数 |

使用细节见[快速上手](workbench-quickstart.md)、[画布](assistant-canvas.md)、[团队自动准备](teamops-crew-tools.md)、[会后跟进](teamops-meeting-followup.md)、[成效口径](teamops-impact.md)。

## 升级前后

1. 保留现有工号、站点配置、统一模型、凭据引用、桌面配对、WeTask 映射和企业适配。记录旧版本，备份数据库及文件并在隔离副本验证恢复。暂停新任务，排空旧解析和执行实例，记录未决外部写入，停旧版消费者。不要让新旧节点同时消费。**所有节点必须能读取同一份文件和版本**。
2. 先让一台新 Java 实例按仓库 SQL 完成迁移，检查启动日志和下列对象。再扩展同版实例，更新 Web，确认 Worker 可读共享文件并可用既有模型。表更新为增量操作，不能删除历史资料、清空未决状态或替用户开启授权。
3. 跑通本人新建、取消、停止、撤权、重进、原版本下载、另一账号拒绝和真实审批后，再按任务书恢复受控流量。异常时先停新增消费，保全变更与回执。仅在确认兼容后回退应用。若需要恢复备份，先隔离副本并对账备份后发生的写入，不能重放邮件、派单或文件提交。

| 迁移内容 | 观察重点 |
| --- | --- |
| `file_version.parse_lease_id`、`parse_lease_until` | 文件版本就是解析队列。默认每节点 8 个并行解析名额，可通过 `finflow.knowledge.concurrent-parses` 设为 1 到 32。租约 90 秒，每 15 秒尝试续约。可接管旧版无租约的处理中记录，迟到写入失效。完整索引和状态原子提交，查询过滤未就绪版本 |
| `assistant_crew_run.daily_due`、`daily_seen`、`daily_formats` | 私人场景等待解析或名额时，数据库状态为 `WAITING`，页面显示具体阶段，不占模型执行名额。每人最多 10 项等待，超过一小时提示检查后重试。真正发起推理后不会因丢失租约自动重放 |
| `assistant_canvas_review` | 选段、版本、双方身份及请求号。未回复时可撤回。同事已看过的内容无法收回。发布新版本不自动把新正文给旧评审人 |
| `team_draft_policy`、`team_draft_job` | 组织、项目、本人、成员版本和任务版本共同限定范围。成员变更需重新核对。检查暂停、转手动、任务改派和重复认领。每人跨项目 24 小时最多 20 次匹配，同时最多处理两项 |
| `team_meeting.mail_skipped_version`、`team_impact_sample.edition_id` | 历史纪要无忽略标记，历史反馈默认不归因到指定流程版本。禁止按推测批量回填 |

以下只读查询用于检查队列分布。若有异常，结合程序健康状态和时间窗口分析，不修改状态来制造成功记录。

```sql
select parse_status, count(*), min(created_at)
from file_version where parse_status in ('QUEUED','PROCESSING') group by parse_status;
select status, count(*), min(created_at)
from assistant_crew_run where daily_seen = false and status in ('WAITING','RUNNING') group by status;
select state, count(*), min(due_at) from team_draft_job group by state;
```

## 本地复测

在隔离环境构建前后端。使用临时账号、临时库和回环地址。模型场景需要另行启动项目 Worker 和兼容本地模型，命令使用本轮的回环端口。运行前确保不是生产系统、个人真实会话或企业回调。针对目标机器补充 `--chromium`、`--java`、`--jar` 和 `--dist` 时先查看对应脚本帮助。

```sh
set -eu
python3 -I scripts/check_welink_boundary.py
(cd frontend && node --test tests/*.test.mjs && npm run build)
(cd backend-java && mvn -Dtest=KnowledgeParseLeaseTest,CrewTableTest,TeamCrewLeaseTest,AssistantCanvasTest,TeamImpactTest,TeamDraftDispatcherTest,TeamInboxTest,EnterpriseDeliveryTest,EnterpriseAgendaTest package)
python3 -B scripts/verify-teamops-postgres.py --workbench
python3 -B scripts/verify-workbench-quickstart.py
python3 -B scripts/verify-teamops-everyday.py
python3 -B scripts/verify-teamops-series.py
python3 -B scripts/verify-teamops-impact.py
python3 -B scripts/verify-workbench-daily.py --files 3 --formats docx xlsx pptx pdf --worker-port 18594 --model-port 18593
python3 -B scripts/verify-workbench-daily.py --files 50 --worker-port 18594 --model-port 18593
python3 -B scripts/verify-assistant-canvas.py --worker-port 18594 --model-port 18593
(cd backend-java && FINFLOW_CREW_TEST_WORKER_PORT=18594 FINFLOW_CREW_TEST_MODEL_PORT=18593 mvn -Dtest=TeamDraftDispatcherTest test)
```

## 实测结果和落地边界

本轮在本地 Linux、Java 21、H2、临时 PostgreSQL、Chromium、真实 Python Worker 和回环 Qwen2.5-1.5B-Instruct 上分批测试。上面的命令是复测入口。研发期间使用定向集合、隔离构建目录和不同工作进程，批次有重叠，不加总为唯一测试数。

- 前端 449 项测试通过，Vue 类型检查、Vite 生产构建和 WeLink 桌面边界扫描通过。构建仍有大分块警告。
- 后端团队回归批次 124 项中 122 通过，2 项需要独立配置。补好测试环境后，真实 Python 标准输入输出桥接测试 1/1 通过，含真实模型的团队自动准备测试 5/5 通过。模型实际生成 Word 并核对 23 加 28 等于 51，未替员工提交。另一批成员执行及资料测试 25/25，最终打包的解析、表格和后台租约测试 20/20 通过。
- 临时 PostgreSQL 分别验证起草租约、日程、外发和待办 35/35，画布和待办 15/15，成效 3/3，解析租约 2/2。团队自动准备与团队任务 10 通过，另 1 项真实推理仅在 H2 执行。包含两个实例竞争、过期换领、迟到写入、索引中途异常回滚、手动重试、取消与版本变化。
- 表格用含引号内换行的 120,001 条实际记录核算，合计 29,995.00，并校验最值、摘要不匹配和非法输入。本项针对 UTF-8 CSV、TSV 的确定性统计，不能推断 Excel 的公式、透视表或业务口径正确。
- 浏览器验证了个人起草与选段、同事待办回复、AI 评审、主动采纳、恢复旧版、另一工号拒绝和窄屏可操作性。团队侧验证授权后本人认领、无法安全匹配时交回手动、暂停、流程版本归因、退回及三人反馈后撤回。会议侧 10 项检查通过，涵盖结构化设备回执、显式补查、缺少指令依据不派发、按场次防重、主持人私有草稿和暂停。使用隔离的设备协议测试数据，未运行企业 CLI。
- 首次使用浏览器脚本 8 项通过，包括两个入口粘贴并移除截图、零项目登录、切换后找回未提交内容、移动端认领和返回原团队任务。粘贴测试在 Chromium 内构造文件粘贴事件，不读测试机的系统剪贴板，也不证明截图 OCR 质量。
- 一次提交 50 份短文本，关掉发起的工作台标签页，只通过 API 观察。服务端完成解析、提取、起草、核查和修订。目标中没有提供答案。终稿包含第 1、25、50 份的三个不同风险编号。重新打开验证未读、本人查看后消除、跨账号拒绝、50 份依据链接、末份原件字节、画布与私人流程复用。此项只证明这批材料及断言，不能推断每份事实都正确，也未测试 50 份大型录音。
- 3 份独立材料的多成果测试用实际 Worker 生成 Word、Excel、PPT、PDF。第一次跑到 ZIP 摘要均通过，后续原件断言因测试脚本用同名变量覆盖了预期风险编号而失败。修正测试变量后用最终 JAR 重新从关页跑到私人流程复用，原件、整包 SHA-256 逐项比对、Office 内部文件结构、PDF 文件头、跨账号拒绝均通过。文件结构验证不评价每个数字和排版的正确性。

## 仍需在内网放行前实测

- 现有工号 SSO 主体映射、跨组织撤权、员工本机的 WeLink 转写和扫码、员工电脑浏览器与接管、WeTask MCP 真实权限和回执、Outlook 实际收件及审批。没有在此环境访问公司账号、调用员工 CLI 或外发邮件。
- 用公司的站点模型核对文件内容、专业术语、数据、引用、真实跨系统意图和任务匹配。关键数字抽查原件。自动准备、评审、采用意见、正式提交、验收分别有自己的状态。对外部系统已完成的操作依各系统能力对账和纠正，没有通用撤销。
- 只在浏览器授权、站点安全且仍有页面打开时尝试系统通知。页面关闭后靠服务端未读记录，下次登录查看。未测试公司设备策略、休眠和浏览器后台节流。
- 画布是版本化文字和表格草稿，评审分享明确选段。不支持多人同时修改 Office 二进制原件。成效看板的实际节时和修改程度依赖自愿反馈。不同业务场景的效率、准确率及千人混合流量要使用企业真实配置与合规测试集重新测量，[第二轮测量](teamops-workbench-round2.md)不能作为本版生产容量承诺。
