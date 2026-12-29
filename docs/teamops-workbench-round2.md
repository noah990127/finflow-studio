# 第二轮验收记录与复测方法

本轮以 `codex/teamops` 的 `1b2b027` 为起点，功能提交为 [`4a86717`](https://github.com/noah990127/finflow-studio/commit/4a8671780182f32143d67189cf26814e29c475c4) 和[会前提醒](https://github.com/noah990127/finflow-studio/commit/aa47e97411ebb4311f444960b41f108c4dacd55e)。部署取包含后续验收文档的分支最新提交。增量覆盖[复核表](teamops-workbench-readiness.md)中的 18 项能力和 3 项专项。部署时读[内网 Agent 任务书](teamops-workbench-agent.md)，用实际取版 SHA 关联每轮结果。以下为隔离研发环境的证据。企业适配器使用协议测试数据，未调用生产系统，未使用企业身份或员工电脑。

## 操作顺序

1. **员工**从个人页进入场景起草，拖入材料，选用个人偏好和自检。点「资料覆盖」找到终稿未提到的文件并下载相应版本。在画布核对选区、改稿、恢复或导出。
2. **管理者**输入任务原话，在当前项目核对每项分工和期限。对话也可委派 AI 成员。需交给同事或 AI 的上下文，从已保存记录选择具体段落，提交前复核。
3. **会议主持人**从本机对应的已绑定例会回顾上场未结行动，优先处理阻塞。会后核对修订及重复任务。纪要收件人、正文、正式任务和可选附件一起核对。
4. **任务负责人**从个人待办工作。关联工单自动同步进度。若上游支持整组附件，可在提交验收时勾选同步指定成果，核对目的工单。确认后看附件回执。单独核对个人独立工单的委派和回传。
5. **领导**按优先次序查需协调的风险和行动，看真实交付物后验收。验收标准可约束 AI 起草和自检，业务判断仍由负责人做。通过审核的个人方法发布为团队标准后按权限检索。

## 放行前必须核实的差异

| 项目 | 本轮默认行为 | 内网放行证据 |
| --- | --- | --- |
| 登录与执行位置 | 沿用原工号、映射、站点统一模型和桌面配对 | 两名员工、两台电脑、不同组织，在各自本机读到各自会议。服务端无 WeLink CLI 或员工网页代操作 |
| [WeTask 成果](teamops-wetask-files.md) | 默认不开启团队附件，原进度仍可用 | 所有 Java 和网关升级，SDK 1.9.0 同时消费进度和附件。本人确认一组文件，上游按键、版本原子落单，下载后各摘要与顺序吻合 |
| [Outlook 纪要](teamops-meeting-followup.md) | 任务按共同可见范围筛选，默认无附件 | 收件人实收与审批版本一致。开启后 TXT 与批准正文摘要相符，拒绝缺失及错序回执 |
| [Agent 操作](teamops-agent-connections.md) | 24 小时可见历史，未决写入最长防重 30 天 | 可信适配器持久保存原租约检查点，断网后只查询和补回执，不向模型暴露租约，终态不能被替换 |
| [AI 委派](teamops-crew-tools.md) | 同一成员可在个人和团队使用。显式确认后按交集读取。委派不复制临时权限 | 测真实模型、跨系统来源与权限变化，核对文件事实、上游实际记录和人工修改成本。公司新知识源逐个核实 ACL |
| 数据和回退 | 兼容已有资料与配置，旧文档不批量改写 | 核实增量列、旧稿可读及重新解析。降级前停新写，消化或隔离未决请求，不能切回不认识附件的消费者 |

## 复测指令

在独立环境使用 Java 21、项目 Maven 与 Worker 依赖、Node、Chromium、Playwright、PostgreSQL 及客户端工具。PostgreSQL 脚本由非 root 用户执行，只使用各自创建的临时库。运行前检查磁盘、进程和端口。命令从仓库根目录执行。需要 Worker 的命令使用已激活的项目 Python 环境。生产环境和公司网关不作为压测目标。

```sh
python3 -I scripts/check_welink_boundary.py
PYTHONPATH=scripts python3 -B -m unittest discover -s scripts/teamops_bridge/tests
python3 -B -m unittest scripts.tests.test_studio_site scripts.tests.test_wetask_inventory scripts.tests.test_wetask_transport
(cd worker-python && python -B -m pytest -q tests/test_opencode_runtime.py tests/test_document_parser.py tests/test_document_preview.py tests/test_deliverables.py tests/test_knowledge_evaluation.py tests/test_fixed_work.py)
(cd frontend && node --test tests/*.test.mjs && node_modules/.bin/vue-tsc --noEmit -p tsconfig.app.json && node_modules/.bin/vite build)
(cd backend-java && mvn -Dtest=AssistantCanvasTest,TeamMeetingReviewTest,TeamMeetingLookupTest,EnterpriseAutoDispatchTest,EnterprisePolicyTest,TeamAgentCrewCatalogTest,AgentConnectionsTest,TeamAgentCrewRunTest,CrewMaterialsTest,CrewPlanTest,TeamCrewTasksTest,WeTaskCrewRouterTest,TeamSeriesDirectivesTest,TeamAgentMeetingsTest,EnterpriseDeliveryTest,TeamDevicesTest,TeamTaskTest,WorkTemplatesTest,TeamMeetingTest,ExecutionCapacityTest package)
python3 -B scripts/verify-teamops-postgres.py --workbench
python3 -B scripts/verify-teamops-cluster.py
python -B scripts/verify-studio-scheduling-cluster.py --database-outage
python3 -B scripts/verify-teamops-device-cluster.py
python3 -B scripts/verify-teamops-series.py
python3 -B scripts/verify-teamops-everyday.py
python3 -B scripts/verify-teamops-staffing.py
python3 -B scripts/verify-teamops-workspace.py
python3 -B scripts/verify-workbench-quickstart.py
```

[桥接 SDK](teamops-bridge.md)需在干净的虚拟环境中安装构建的 wheel，再从仓库根目录执行 `python -I -B scripts/teamops_bridge/tests/verify_installed.py`。启动隔离的本机测试模型及测试 Worker 后另测真实推理。本轮复现使用回环端口 18593 和 18594。若端口冲突应替换成独立测试服务的实际端口。浏览器脚本可附加 `--chromium` 指定系统浏览器。仅需本地推理兼容接口，不使用公司密钥。

```sh
(cd backend-java && FINFLOW_CREW_TEST_WORKER_PORT=18594 mvn -Dtest=TeamCrewFormatsTest test)
python3 -B scripts/verify-workbench-daily.py --files 50 --worker-port 18594 --model-port 18593
python3 -B scripts/verify-assistant-canvas.py --worker-port 18594 --model-port 18593
python3 -B scripts/verify-teamops-capacity.py --users 1000 --concurrency 1000 --write-concurrency 20 --counts-only
python3 -B scripts/verify-teamops-capacity.py --users 1027 --concurrency 1000 --write-concurrency 20 --counts-only --regression --nodes 2 --rounds 2 --profile-sql --watch --mixed-rounds 1
```

容量脚本的回归模式需要 aiohttp、psql 及 pg_stat_statements。模型参数与脚本另见[模型容量专项](teamops-capacity.md)。压测用固定合成数据，不把吞吐外推为企业生产承诺。

## 本轮实测

### 按角色走工作台

生产构建配合真实 Java 服务和 Chromium，在 360px 与 1280px 视口验证。浏览器记录同一场景起止间的真实鼠标点击和路由跳转。计时包括服务等待、界面动画和浏览器自动化等待，未计算人工阅读、键入和思考。测试中另做了修改、返回、取消操作，未计入下表标准步骤。

| 起点到终点 | 点击 | 页面跳转 | 单次脚本耗时 |
| --- | ---: | ---: | ---: |
| 新组织到添加成员表单 | 1 | 0 | 142 ms |
| 已输入原话到待核对的交办稿 | 1 | 0 | 221 ms |
| 核对完成到确认派发 | 2 | 0 | 827 ms |
| 员工个人首页到打开并认领 | 3 | 0 | 5,107 ms |
| 已填进展到领导看到实际 40% | 1 | 0 | 2,980 ms |

验证了两个截止时间分别核对、未确认零派发、求助与提交使用独立草稿、要求补充到复核通过、三方选段交接、改派后的旧权限失效、代理验收与撤销。验证项目只在本地解除关联、上游队列无删除、重接原项目、分页去重、未知回执对账和移动端进度更新。首次使用覆盖无项目起草、切换工作台、历史上下文、未上传文件保留与刷新清除、超量拒绝及原任务返回。内网仍需记录两类真实初次使用者的完成率、耗时和误解项。

### 两个服务实例与故障恢复

- 在临时 PostgreSQL 上并行启动两个 JVM，验证空库建表、仅一份初始记录、跨节点会话、同一份 XLSX 只发布一次。配置错误导致启动失败后迁移锁释放。重启旧结构，保留旧数据，恢复中断的文件转换。
- 在真实 Worker 运行固定 SQL，手动、单次、周期分别产生 30、100、200 的 CSV 汇总。强停保存周期调度的 JVM，同时让专用测试库离线 13 秒，跨过首次到期点。另一实例恢复后读到三个独立运行编号、两条调度历史和三份成功输出。只验证了这个故障窗口。
- PostgreSQL 双节点配临时证书和设备协议测试端，同一周期事件并发只导入一场和一项任务。强停一个节点、重连 WSS，租约过期后换领，过期回执返回 409。相同会议号不同开会时间分别入账，第二场能回顾前一场，撤权返回 401。WebSocket 即时提示限连接所在节点，跨节点由设备轮询领取。未调用员工本机真实 WeLink。
- 最新前端与 Java 包在 Chromium 配合本地 HTTPS 设备协议端完成了周期授权、无证明待审、有证明派单一次、移动端待办、上场行动项、暂停与重开纪要。增加一场半小时后的例会，打开日程自动提示上场有一项未完成，展开后跳转到正确的原任务，无关同事无法读回顾。没有访问内网会议系统。
- 在清洁虚拟环境安装 SDK 1.9.0，跑通 HTTPS 鉴权、接口字段、重复会议、Outlook 任务及 TXT 摘要、个人和团队回执、只读对账。真实企业上游的投递、条件写入与本地协议测试分开验收。

### 容量与排队

本机共享 4 个逻辑 CPU 的配额。数据库、Java 和压测客户端同机。基线单节点 1,000 账号、973 条员工任务通过交办、认领、更新、提交、审批和验收后可见检查。在附件回执和批量资料修订后的最终 Java 包上，单节点同样走通了 973 项验收，账号激活用时 109.42 秒，脚本报告的业务阶段用时 42.77 秒。下面是本轮双节点的另一组测试，覆盖 1,027 个账号、5 个部门、20 个小组和 20 个项目。1,000 名员工各有独立任务。合计 32,266 次分阶段请求，脚本断言失败 0，含 1,025 次预期拒绝。读阶段两轮热数据按所有样本计算分位值。千人突发写入期间每个 CPU 统计周期都观察到限流，并行有本机推理与其他回归，未隔离测量生产延迟。

| 场景 | 样本 | P50 / P95 / P99（毫秒） | 每秒请求 |
| --- | ---: | ---: | ---: |
| 读取待办修订号 | 2,000 | 403 / 873 / 1,025 | 855 |
| 读取收件箱 | 2,000 | 758 / 1,641 / 1,838 | 621 |
| 读取待办角标 | 2,000 | 484 / 1,057 / 1,390 | 762 |
| 管理者查询 | 54 | 147 / 240 / 254 | 112 |
| 20 并发更新进度 | 1,000 | 100 / 196 / 256 | 185 |
| 1,000 并发更新不同任务 | 1,000 | 2,505 / 4,632 / 4,897 | 165 |
| 读写混合 | 2,050 | 56 / 135 / 183 | 301 |

写后切换节点复查，另改一人的任务后，1 人收到变化、999 人保持未变化，后续 1,000 人全部回到未变化。高峰写入仍会排队，禁止将上述数据解释成千人同时推理或同一工单可以千人同时修改。内网应在自己网关、硬件和并发预算下设定延迟目标，记录拒绝、出站队列最老待办、数据库连接等待和模型服务队列。脚本输出按阶段的 SQL 分类聚合及 CPU 限流统计。

本机 llama.cpp 单槽 Qwen2.5-1.5B-Instruct 短输出探测共 12 次全部核对通过。4 和 8 并发的 P95 为 3.12、5.96 秒。占满槽位后探测端点出现 503，但推理请求排队完成。另用 Java 并发准入测试检查额度。小样本不证明业务答案正确率。

### 分层回归

同一批测试会在修订后重复执行，以下按运行批次记录，不合并计算总数。前端及 Java 均已完成构建。

| 验证层 | 结果 | 说明 |
| --- | --- | --- |
| 前端 | 443 通过，0 失败 | Node 测试、Vue 类型检查和 Vite 生产构建通过。构建仍提示个别包较大，需在企业网络测首次加载 |
| 后端 | H2 首轮 156 通过，修订后分别 103、50 通过 | 定向回归覆盖偏好、材料、画布、委派、审批、会议、团队写入及限额等。后续仅重跑受影响集合 |
| PostgreSQL | 110 通过，另一次针对交付和配额的组合测试 16 通过 | 复测包含真实文件、过早验收、旧回执及重复请求。配额为独立并发测试 |
| Worker | 115 通过 | 包括提示词、文档解析、预览、交付、知识评估与固定工作。OCR 和转写使用本地模型 |
| 桥接层 | SDK 61 通过，站点和 WeTask 相关用例 19 通过 | 独立验证安装产物、站点 staging、临时 Compose 卷、回环 TLS 和 MCP 协议。服务端未调用员工 CLI |

### 50 份资料和成果画布

- Chromium 从无项目的 360px 个人页启动周报，提交 50 份独立短文本，刷新后从已保存任务取得结果。首份、第 25 份和末份各有一条不同的阻塞编号，用户目标不提供答案。未合并重复材料时，同机并行压测和小模型产生了两次输出截断，浏览器执行完 600 次轮询后仍停在第二步，按超时失败记录。
- 修订后，对版本和正文完全相同或仅一个标注编号不同的连续短报告合并送入模型，保留编号顺序，原记录逐份独立。用同一批材料和模型重跑，四步全部成功，逐份核对 50 份已保存材料，三处风险编号全部出现在终稿。另验资料覆盖筛选、50 个原件链接、末份下载字节及第二用户被拒、恢复后进入画布和保存个人流程。两次运行的并发负载不同，不以此估算加速比。
- 在单独的画布场景中用两个私人 AI 成员实际起草，检查可视表格、行内编辑和只发送所选文字。移到 360px 后核对第二版 Word 的正文及 PDF 文件头，恢复第一版另存为第四版，复查第二版原文未变。按版本和定位词核对解析原文，显示真实片段，核对结果没有替换原文。另一账号读取依据和导出均被拒。
- 这些结果不代表 50 份大文件、不同语言或复杂表格也有相同耗时和召回率。内网应按各自模型上下文和输出限制，混合长短文档、截图、表格和录音，人工比对抽样事实与来源。
