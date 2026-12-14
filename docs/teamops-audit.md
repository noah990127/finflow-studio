# Databuddy TeamOps · 现状盘点与差距报告

基线为 noah990127/finflow-studio 的 codex/manual-recording，提交 5fe5996f7ab1682f709daa8d9649011a6cf0e98c。远端无 manul_recording，已与需求方确认分支。审计先于业务改动。仓库原名 Nexus studio，源码包使用 finflow/finbtp。以下路径相对于仓库，Java 包根为 backend-java/src/main/java/com/finflow/studio。检查范围覆盖 858 个受版本控制文件的目录清单、运行入口、关键数据流、配置和测试，不代表逐行安全认证。

## 现状与复用决策

```mermaid
flowchart LR
  Browser[Vue 3 / Pinia / Element Plus] -->|Cookie /api| Java[Spring Boot 4.1.1 / JDK 21]
  Java -->|JdbcClient / schema.sql| SQL[(H2 或 PostgreSQL)]
  Java -->|BlobStore| Store[(本地或 S3 / MinIO)]
  Java -->|WorkerClient| Worker[Python 3.12 / FastAPI]
  Worker --> CLI[Codex / OpenCode / Skill]
  CLI -->|run token| Gateway[AssistantAgentGatewayController]
  Gateway --> Java
  Worker --> Model[模型路由 / Whisper / 文档生成]
  Java -->|定时轮询| Jobs[固定工作 / 工作流调度]
```

| 检查点 | 核实到的实现与复用 | 差距和处理 |
| --- | --- | --- |
| 入口与交互 | frontend/src/App.vue 登录后进入 views/ProjectWorkbench.vue，Pinia 维护个人项目，#/join 与 #/work-share 处理邀请和分享。api/client.ts 统一超时、同源请求和 401 事件。Vite 7、Nginx 代理 /api | 无通用 router。新增独立 #/team 入口及按需加载组件，退出清空团队状态，遵守 frontend/AGENTS.md 的简洁和可达性要求 |
| 身份与数据范围 | auth/AuthenticationFilter、SessionTokenService 校验 JWT、账号启用和 session_version，FixedAccountService 支持邀请和停用。project/ProjectService 按 owner_id，assistant/WorkSharingService 提供 VIEW/RUN | ADMIN/USER、分享与企业角色不同。ActorContext 未绑定会返回 default，团队接口须拒绝未绑定身份。未接 SSO。个人项目、会话和文件不自动共享 |
| 持久化 | pom.xml 引入 JDBC、H2、PostgreSQL；application.yml 默认文件 H2 PostgreSQL 模式，spring.sql.init.mode=always；schema.sql 增量 DDL。MySQL、Gauss、DuckDB 同时用于数据连接等功能 | 没有独立 Flyway/Liquibase 链。现有脚本开头删除历史 shared_workspace 等表，升级前备份；团队新表独立命名、复合租户键、索引、幂等脚本 |
| Agent 与工具 | worker-python/app/agent/{codex_runtime,opencode_runtime,opencode_bridge}.py 共用技能发现、目录、执行；worker-python/skills，app/llm.py，app/fixed_work.py，Java WorkerClient.fixedWorkModel 有无工具的固定模型入口。AssistantExecutionService 绑定 actor，StudioMcpController 为另一 HTTP 工具门面 | 旧 MCP 写入仅检查非空确认串，不能借此批准团队派发。只暴露授权查询和建议，模型不得直接改库。模型不可用要明确标识，允许本地规则和人工校订 |
| 文件与会议 | storage/BlobStore 本地或 S3，WorkerClient.parse → /v1/files/parse → app/document_parser.py，faster-whisper 有音视频分段时间；manual_recorder 为网页操作录制 | 不含可靠说话人识别、会议原文版本、纪要确认、行动项来源、录音同意。须保留未知字段，限制原文读取，不能从任务授权反推会议访问权 |
| 队列与验收 | assistant/FixedWorkService、workflow/WorkflowScheduleService、schema 的 fixed_work_run 等已有队列、恢复和定时任务。deliverable/DeliverableService 与 Python 生成文档、PPT、报告 | 工序完成和质量门不代表业务验收。需独立状态机、幂等、证据、退回、通知与督办。未发现通用邮件投递或团队 Outbox |
| 运行和发布 | scripts/start-local.sh、scripts/verify.sh、docker-compose.yml、docker-compose.internal.yml、deploy、frontend/nginx.conf。生产配置校验见 auth/ReleaseConfiguration | 浏览器与模型运行依赖独立配置。演示数据源和应用库必须分开，检查 data/SecretResolver 的环境变量引用权限；禁止把数据库、Worker、默认账号和调试端口暴露给终端用户。核查上传上限、密钥备份与容量 |

## 基线实测

在干净版本运行，构建工具、缓存与环境置于仓库外或忽略目录。frontend 执行 npm ci、node --test tests/*.test.mjs（148 通过）、npm run build（通过，有体积告警），额外指定 vue-tsc --noEmit -p tsconfig.app.json 通过，避免仅检查空 references 根。项目没有独立 lint 命令。worker-python 在 Python 3.12 安装 dev,browser 后 pytest 首轮 106 失败，主要缺少 browser_use、a2a 和 Playwright 浏览器。Java 初始只有 JRE，补齐 JDK 21、Maven 3.9.11 并配置环境代理。保留原始后端快照独立运行 mvn test。完整重测及环境差异见随交付的验收记录，不能将 README 旧快照当作本分支结果。

## 架构决定与实施顺序

1. **边界**。在同一 Java 控制面新增 teamops 领域、同源 REST 和轻量工具适配器。复用事务、账号、对象存储和 Worker。个人项目包含私有资源与执行权限，另建组织项目能避免扩大其授权。不上第二套项目系统、图数据库或消息中间件。
2. **事实与建议**。先完成组织、项目、任务及读模型。每次写入校验成员、组织树/项目范围、状态与并发版本，并在事务内记录事件；验收人和负责人分开。使用数据库中的版本号通知页面刷新，避免长连接缓存失效。拒绝前端传入操作者。以多用户真实数据库、非法流转、重复请求、权限测试为退出条件。
3. **输入与确认**。在上述权限基础上接入一句话安排、转写/会议上传、纪要提取和建议。模型输出校验后可修改，歧义留空；主持人发布和领导派发独立确认。以来源定位、重放、重复转任务及越权测试验收。
4. **分派与督办**。依赖任务事件，按技能、范围和负荷推荐，自动汇集拒领、阻塞、延期、过期、验收队列。实现站内通知、调度和重试，按接收者权限二次过滤。邮件需机构的服务与投递配置。测试时间边界、重复运行、失效权限和重启。
5. **管理分析**。复用同一可见任务查询，先看需决策及风险，再按下属组织、项目、责任人下钻。个人待办优先下一步。问答和报告披露口径、时间、来源。以明细和计数对账、浏览器双会话联动验证。
6. **上线关口**。补充部署、备份、回退和监控。企业身份源、外部模型数据政策、邮件服务、真实并发、灾备与 HA 必须按部署条件单独实测。未经验证不得声明千人并发或完成上线。验收矩阵区分已测、部分和待验。
