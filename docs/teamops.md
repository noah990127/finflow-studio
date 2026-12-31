# Databuddy TeamOps 协作设计与验收

当前团队工作台使用 `codex/teamops`。初始审计基于 `codex/manual-recording` 的 `5fe5996`。先阅读[现状审计、复用清单及实施顺序](teamops-audit.md)。[功能复盘](teamops-review.md)按原始验收场景区分已测与待办。数据来自当前登录人的授权范围。应用启动不会添加团队、样例任务或伪造的运行结果。

企业集成前请核对 [WeLink、Outlook 与 WeTask 接入条件](teamops-enterprise.md)。其中包含会议及群关联、授权自动派单、工作台进度口径和 WeTask MCP 只读检查。部署方可直接使用[内网 Agent 实施任务](teamops-agent-handoff.md)。

[AI 协作复盘与上线边界](teamops-ai-native-review.md)解释了个人委派、正式进度、验收和目标的区别，内网部署和验收请使用[上线清单](teamops-rollout.md)。

[升级与回归清单](teamops-rollout.md)串联企业登录、项目授权、会后补查、AI 成员工具、执行租约、方法效果和千账号容量测试。

## 工作入口

要把例会接入项目，在[团队对话](teamops-agent-chat.md#在对话中管理例会)输入「绑定例会」。可选本场或整个系列，也可以一次说清项目和会后自动处理要求。操作卡会核对本人电脑、项目和授权，确认后生效。

[个人设备与 WeLink CLI](teamops-devices.md)由员工自己的电脑执行，适合只有桌面登录态的企业。

[目标分工、执行跟踪与复盘](teamops-execution.md)串联计划、派发、个人执行、独立验收和方法复用。配套操作包括[授权与审计](teamops-governance.md)、[草稿与项目计划](teamops-planning.md)、[忙闲和转派](teamops-staffing.md)、[综合简报](teamops-publications.md)、[会议跟进](teamops-meeting-quality.md)及[转写恢复](teamops-transcription-recovery.md)。

[今日重点与验收手册](teamops-today.md)串联[决策中心](teamops-decisions.md)、[阶段核验](teamops-stages.md)、[项目目标与会前简报](teamops-objectives.md)及[项目方法库](teamops-playbooks.md)。管理概览优先显示待处理的决定、目标偏差及工作安排。回顾只记录当前用户查看到的版本，不会代替通知或业务操作。

## 两个工作台如何协作

**只维护一条任务。** 团队记录对谁负责、何时交付、验收标准和结论。个人工作台承载准备过程。成员不必把同一项工作再建一次，也不用给不同层级重复写进度。

1. **领导开完会**。打开「团队工作台 → 会议」，导入文字、字幕或获同意的录音，核对纪要再发布。选择有依据的行动项生成草稿，补全负责人、期限、独立验收人和标准后确认。临时交办可直接输入一句安排。未决信息留待补充，草稿不会通知候选人。
2. **部门经理接手**。管理概览按所辖部门和项目显示待决策、阻塞、拒领、延期、逾期和待验收。把跨部门工作放在有明确名单的项目里。能够管理该范围的人员可拆子任务和编排前置依赖。撤销或改派时记录原因。核心成员可担任项目负责人，无需授予整个企业的访问权。
3. **成员开始工作**。个人页出现「团队待办」和数量。跨组织合并自己负责、协作、待自己验收的工作和有管理权的自建草稿，另列需要本人操作的决策，可直接在个人页处理。可按今日到期、待认领、进行中、临期、阻塞等筛选。团队页认领后也能点「在个人工作台处理」。两处打开同一个详情，在这里更新、报阻塞、申请延期或提交。
4. **让 Agent 做准备**。点「交给个人 Agent」先预览可编辑文字，默认按任务状态起草工作要求，引用标题、标准和期限。可主动加入阶段名称、状态及权重或当前项目内已发布的方法。确认后在当前个人项目内创建独立的未发送草稿。从首页开始时自动创建或使用本人的「个人空间」。原对话草稿保留。发送才调用个人项目已配置的 Agent，依然受原有工具权限和审批规则约束。不要把组织禁止外发的数据发送给外部模型。
5. **交付给团队**。点「回到团队任务」或重新打开待办。进展说明里写明唯一百分比可预填人工进度。更新进展或提交验收时可以选本人当前项目中的成果，查看版本后勾选确认。系统只在说明为空时为附件拟一句文字。也可填授权的成果链接，或在提交时解释免交原因。链接的访问控制和版本由目标系统管理。
6. **验收与复盘**。验收人可下载当时的交付副本并查看历次进展、证据和退回理由。退回后原任务继续修改，验收通过后从个人待办移出，团队任务中心保留历史。日报和近七日简报由当前权限内的任务活动汇总，可追溯到明细。聚合数字用于协调工作，禁止用作自动绩效打分。

### 已接入企业服务时

项目关联、自动派单和外发分别授权。日程可绑定单次或整个周期，绑定后能打开该项目的会前简报。主持人在精确范围开启授权规则后，符合条件的 WeLink 发言可以在纪要仍为草稿时直接派单。群聊仅接收主动选择转交的片段，先由本人在浏览器查看并核对。独立验收、成果快照与个人隐私规则不变。

概览的「需要我处理」包含可直接协调的阻塞、本人待审延期和验收及需分派事项。管理员向阻塞任务发出 GUIDANCE 后，负责人收到站内通知，事项转入「已协调待反馈」，任务仍受阻。重新阻塞需重新处理。概览进度条按已验收的正式任务占比展示。点待验收数量可查看明细。旁边的总进展是正式任务执行进度的等权平均，详细口径见企业接入说明。

### 数据边界

| 数据 | 谁能看 | 何时同步 |
| --- | --- | --- |
| 个人项目、聊天、浏览记录、录音、输入资料 | 延用个人项目原有权限和显式工序分享 | 进入组织或关联任务不会扩大访问范围 |
| 个人 Agent 的工作稿 | 当前本人会话。未发送文字保留在浏览器。服务端只保存返回任务所需的账号、项目、会话、组织与任务标识，换设备后重新校验当前权限 | 发送前可编辑。没有向团队自动转发对话的路径 |
| 团队任务 | 当前有权管理者、仍在范围内的任务参与人 | 认领、更新和验收写同一任务及历史。可见页面每 3 秒查版本，切回页面补查，失败退避 |
| 会议与任务依据 | 主持人和授权参会人按发布状态读取。任务读者仅因任务获得其中引用的片段 | 发布、更正、转任务分别记录。原始录音由主持人在留存期内回放 |
| 成果副本 | 每次下载重新校验任务权限，记录下载账号和时间 | 提交前校验本人、项目、资源、当前版本、SHA-256 和明确同意。原件更新、删除均不改变已提交内容 |

支持 READY 状态的个人输出件 CSV、PDF、DOCX、PPTX，每份至多 10 MiB。技术归档、连接、引用、他人分享的工作和普通输入文件均不可作为个人输出件直接复制。副本以字节内容随任务事件在数据库事务中保存，团队只见文件名、格式、版本、长度、摘要和任务内下载地址。文档内容和元数据本身可能含个人信息，提交人需检查。格式、活动内容和敏感字段检查属于辅助筛查，生产环境需按组织政策接入文件扫描和数据防泄漏控制。团队副本需纳入独立留存和备份策略。

## 架构决定与代码位置

| 决定 | 落点与取舍 |
| --- | --- |
| ADR 1 · 复用 Java 控制面 | `backend-java/src/main/java/com/finflow/studio/teamops` 下按领域划分 Spring 服务。复用 ActorContext、FixedAccountService、JDBC、BlobStore 和 WorkerClient。独立团队项目表隔离个人项目授权，避免第三方项目平台双写 |
| ADR 2 · 成员视图与领导视图共用任务 | `frontend/src/App.vue` 在个人页与 `#/team` 间切换。`views/ProjectWorkbench.vue` 挂接 PersonalInbox，TeamSpace 与个人页复用 TaskDetailPanel。TeamInbox 直接读当前关系。无个人任务复制表，无需跨库同步 |
| ADR 3 · 写入与通知 | TaskService、TaskRules、TeamEvents 绑定同一事务。短时锁组织行，配合对象版本和请求摘要保证一致性。多次查询用一致快照。站内投递随事务提交，外发由持久化队列异步处理。大组织高写入时需观测锁等待 |
| ADR 4 · 按权限计算 | TeamDirectory、TaskQuery、TeamInbox、TeamAnalysis 和 TeamNotices 在服务端限定读写范围。任务页按需聚合，列表分页，支持多节点读同一版本。优先准确口径，高并发下需压测后再决定分区和预聚合 |
| ADR 5 · 事实与建议分离 | TeamIntake、TeamMeetings 调用本地规则或已启用的无工具模型。StudioMcpController 通过 TeamTools 调用相同领域服务。原个人 Agent 运行方式保留。模型无法通过团队工具直接下发、验收、批量发信或执行 SQL |
| ADR 6 · 可验证的交付 | TeamEvidence 复制明确选定的单一版本，在获得组织锁前读取和校验文件，在事务内再次校验。小文件放 PostgreSQL BYTEA 以便原子提交和恢复。大文件用受控链接。库增长、备份时间和留存需要监控 |

### 主要数据关系

下图展示业务关系。具体复合键、索引、空值及外键以 `backend-java/src/main/resources/team-*.sql` 为准。组织内以 tenant_id 与实体标识共同限定查询。空部门表示组织级，空项目表示部门或组织直营任务。

```mermaid
erDiagram
  user_account ||--o{ team_member : joins
  team_tenant ||--o{ team_member : scopes
  team_tenant ||--o{ team_unit : contains
  team_unit o|--o{ team_unit : parent
  team_member ||--o{ team_affiliation : additional
  team_member ||--o{ team_skill : declares
  team_project ||--o{ team_project_member : includes
  team_project ||--o{ team_milestone : plans
  team_project o|--o{ team_task : tracks
  team_meeting ||--o{ team_meeting_participant : invites
  team_meeting ||--|{ team_meeting_segment : preserves
  team_meeting ||--|{ team_meeting_minutes : versions
  team_meeting_segment o|--o| team_task : grounds
  team_task o|--o{ team_task : splits
  team_task ||--o{ team_collaborator : involves
  team_task ||--o{ team_dependency : requires
  team_task ||--|{ team_activity : records
  team_activity ||--o| team_delivery : documents
  team_delivery ||--o| team_output_evidence : freezes
  team_output_evidence ||--o{ team_evidence_access : audits
  team_event ||--o{ team_notice : routes
  team_notice ||--o| team_mail_delivery : queues
  team_tenant ||--o{ team_tool_call : audits
  team_tenant ||--o{ team_intake_run : suggests
  team_tenant ||--o{ team_org_history : versions
```

### 权限矩阵

| 身份 | 可操作范围 | 限制 |
| --- | --- | --- |
| 平台管理员 | 平台账号邀请、停用和新建组织 | 创建后成为该组织 ADMIN。其他组织仍需有效成员关系 |
| ADMIN | 全组织目录、成员、层级、项目、会议和任务管理 | 不能替其他成员认领或代替指定验收人通过 |
| LEADER | 企业所辖业务及跨部门项目 | 组织角色和成员变更由 ADMIN 执行 |
| MANAGER | 主部门及下级组织、受管项目 | 兼属团队不授予其管理权。不能浏览其他平行部门私有任务 |
| 项目负责人 | 管理受托项目和其中任务 | 仅项目授权不产生组织管理权，项目换负责人或调整范围还需部门授权 |
| MEMBER | 自己相关的正式任务、已发布的获邀会议、自身资料 | 项目成员资格本身不授予整个项目全部任务的读取权 |
| 负责人、协作人、验收人 | 负责人认领/拒绝、进展、阻塞、延期、提交。协作人补充进展。唯一验收人通过/退回 | 三者分离。成员停用或失去相关范围后重新鉴权，必要时经理交接 |
| 受委托工具 | 当前登录人及选定组织的只读查询、草稿 | 不接收客户端声明的操作者或管理员身份，不能通过任意确认串提升团队权限 |

## HTTP 与事件契约

同源会话认证。公共前缀 `/api/teamops`，下表中 `T` 表示 `/{tenant}`。写入用新的 `requestId`，网络不确定时用原请求和原键重试。角色、组织授权和真实状态均由服务端校验。更新使用读取时的 `version`。高风险动作须明确 `confirmed=true`。时间使用 ISO 8601 带时区，业务日默认 Asia/Shanghai，展示采用浏览器时区。

| 方法与相对路径 | 输入及响应 |
| --- | --- |
| GET、POST /tenants | 列出本人有效组织。平台管理员传 name、confirmed、requestId 创建 |
| GET /inbox | 本人跨组织事项。filter、page、size、decisionPage 分别筛选任务和翻页。返回 items、total、counts、asOf、revision、decisions。countsOnly=true 仅读计数。刷新同一列表时传 watch=true 与since=上次响应的 revision，无变化返回 204。换页、切换筛选、首次请求或写后刷新时省略 since。详情视图省略 watch，使用覆盖范围更广的版本。见[个人刷新机制](teamops-production.md) |
| GET /inbox/revision | 兼容旧客户端。返回包含成员关系、组织版本与分钟的 revision。勿与 watch=true 的版本混用 |
| GET T/revision、T/directory | 返回 revision、directoryRevision 或授权后的部门、团队、成员、项目及管理范围 |
| POST T/units、T/members、T/members/batch、T/profile、T/projects | 组织编辑、批量入组、自身档案、项目里程碑。具体字段见 TeamOrgService 的请求 record。已有账号每批至多 100 人，平台新邀请界面每批至多 50 人 |
| POST T/members/batch/preview、T/members/batch/confirm | 组织管理员批量添加已有账号。核对时提交 members，每行含 username，可选 displayName、position、unitId、skills、manager。返回 issues、departments、fingerprint。确认时提交原名单、fingerprint、confirmed=true、requestId，事务内重新核对，整批按普通成员加入，返回 count。名单或相关状态变化时重新核对。原批量接口保留 |
| GET T/tasks | 可选 unitId、projectId、owner、filter、q、mine、page、size。页号从 1 开始，每页 1–100 项。响应含 items、total、counts、groups、asOf |
| GET T/tasks/{id} | task、history、父子与前置关系、可见来源。actions 给出当前人可用动作 |
| POST T/tasks | title、unitId、可选 projectId、owner、reviewer、collaborators、priority、description、dueAt、criteria、parentId、dependencyIds、meetingId 与 segmentId。未确认保存草稿，正式任务须有期限和标准 |
| POST T/tasks/{id}/actions | action、version、requestId、confirmed，按动作提供 reason、note、progress、nextStep、eta、dueAt、owner、reviewer、collaborators、draft、evidenceUrl 或 noEvidenceReason。返回最新详情 |
| GET T/tasks/{id}/outputs | 本人可执行阶段，传当前个人 projectId、q、page，返回 items 和 hasMore。每页 20 个候选，按服务端规则过滤 |
| GET T/tasks/{id}/evidence/{version} | version 是任务活动版本。返回独立副本的二进制附件，禁止缓存和内联渲染 |
| GET T/suggest、POST T/brief | 推荐以授权范围、岗位/技能匹配和可见未结量为依据。简报输入 q、unitId、projectId、owner、mine，返回 answer、filter、method、asOf、sources |
| 会议与通知 | 详见[会议接口](teamops-meetings.md)和[通知、邮件策略](teamops-notifications.md) |

个人成果走 PROGRESS 或 SUBMIT 的相同接口。附加 `output` 对象包含 `projectId, resourceId, version, checksum, consent`。须明确 consent 和 confirmed，已选版本失效后需要重新选择。任务读者只获得活动上的 attachment 元数据。HTTP 400 表示输入错误，401 表示登录失效，403 表示当前身份或范围无权限，409 表示状态、版本或幂等冲突，429 表示服务繁忙。出现 409 先重新读取，不能直接改版本重放。

任务主流程为 DRAFT → PENDING_CONFIRMATION → UNASSIGNED → PENDING_CLAIM → IN_PROGRESS → SUBMITTED → ACCEPTED。确认可连续推进多个阶段。拒领、阻塞、延期申请、退回、取消单独留痕。逾期根据期限和状态计算。依赖与子任务未完结会阻止提交或验收。人工进度、附件和验收分开，填写 100% 也不会自动验收。

事务事件 `team_event` 保存 id、tenant_id、actor、kind、aggregate_id、action、details、request_id、request_hash、created_at。相同组织、操作者和请求编号对应同一请求摘要。缺少业务事件时事务回滚。任务历史按任务版本排序，通知按事件与接收者去重。定时服务使用受限系统身份。收件及发送前再次核对范围。

MCP HTTP 门面使用 `GET /api/mcp/team-tools` 发现输入 Schema，`POST /api/mcp/call` 使用已认证会话和 `X-TeamOps-Tenant`。传 name、arguments，草稿另传 idempotencyKey。开放 team.get_today、task.get_stages、decision.search、project.get_objective_risks、playbook.search、team.get_overview、team.get_weekly_report、task.search、task.get、task.suggest_owners、task.create_draft。最后一项风险等级为 DRAFT_ONLY，其他为 READ_ONLY。成功时工具结果的 content 含 success、data、warnings、correlation_id。审计记录工具、操作者、结果和耗时。

## 启动与验收

开发验证使用 JDK 21、Maven 3.9、Node 24、Python 3.12 和 PostgreSQL 17。下列命令从仓库根目录运行，分别在三个终端启动服务。Java 开发模式默认使用 H2，实际多人部署用 PostgreSQL。在仓库外配置凭据，不要把登录信息放进源码。

```bash
cd worker-python
python3.12 -m venv .venv312
.venv312/bin/python -m pip install -e '.[dev,browser]'
.venv312/bin/python -m playwright install chromium
.venv312/bin/python -m uvicorn app.api.app:app --host 127.0.0.1 --port 8001
```

```bash
cd backend-java
export WORKER_BASE_URL=http://127.0.0.1:8001
mvn spring-boot:run -Dspring-boot.run.arguments=--server.address=127.0.0.1
```

```bash
cd frontend
npm ci
STUDIO_API_ORIGIN=http://127.0.0.1:8080 npm run dev -- --port 5174 --strictPort
```

登录本地 `http://127.0.0.1:5174/`。首个系统管理员来自 `FINFLOW_AUTH_DEFAULT_USERNAME` 和 `FINFLOW_AUTH_DEFAULT_PASSWORD`，只在数据库没有该账号时创建。个人 Agent 的实际执行另需按仓库 README 配置运行时和模型。团队本地规则、待办、督办、验收独立可用。录音需按[会议配置](teamops-meetings.md)准备模型。

### 可复现测试

以下浏览器与容量脚本会在目标服务中创建真实账号、组织、文件和任务，**仅用于一次性本机验收环境**。关闭外部邮件与在线模型。使用秘密管理器将该环境的管理员信息注入 `FINFLOW_TEST_USERNAME` 与 `FINFLOW_TEST_PASSWORD`。不要连接在用数据库。脚本不会删除已写入的测试记录。

```bash
set -e
(cd frontend && node --test tests/*.test.mjs && node_modules/.bin/vue-tsc --noEmit -p tsconfig.app.json && npm run build)
(cd backend-java && mvn -Dtest='Team*Test,DataSecretStoreTest' package)
python3 scripts/verify-teamops-postgres.py
export TEAMOPS_URL=http://127.0.0.1:5174
for run in directory lifecycle meeting dashboard personal volume hierarchy
do
    worker-python/.venv312/bin/python "scripts/verify-teamops-$run.py"
done
TEAMOPS_TEST_MEMBERS=1000 worker-python/.venv312/bin/python scripts/verify-teamops-hierarchy.py
git diff --check
```

PostgreSQL 脚本需要非 root 用户和 PATH 中的 initdb、pg_ctl、mvn。每次生成独立密码、新集群和隔离 schema，结束后关闭并回收。真实语音测试另按会议文档设置 WORKER_BASE_URL 与 TEAMOPS_TEST_WAV 后执行 `mvn -Dtest=TeamMeetingRecordingIT test`。全仓回归使用 `mvn -DforkCount=3 test` 和 Python `python -m pytest -q`。全量 Worker 用例还需要 browser-agent-requirements.txt、manual-recorder-requirements.txt 和可运行的隔离浏览器。

### 上线、备份与回退

1. **预检**。先在脱敏副本验证现有 schema.sql。本版已移除启动时删除 shared_work_run、shared_workspace_member、shared_workspace 三张历史实验表的语句。核对历史数据依赖后再决定是否单独归档。业务连接不得指向应用自身主库或持有其权限。hosted 模式已禁止在数据连接里保存或使用服务器 `env:` 密钥引用，历史配置要先改成独立的受管凭据。
2. **持久化**。设置 DATABASE_URL 为 PostgreSQL JDBC 地址，DATABASE_DRIVER 为 org.postgresql.Driver，通过 Secret 注入 DATABASE_USERNAME 和 DATABASE_PASSWORD。定期备份数据库、BlobStore 与 FINFLOW_DATA_CONNECTION_KEY_FILE。为录音、任务交付副本、日志与备份分别配置保留和销毁期限。内部部署示例见 docker-compose.internal.yml。
3. **升级**。停写后做一致备份，保留旧镜像。先启动一个 Java 实例，Spring 按 [application.yml](../backend-java/src/main/resources/application.yml) 的 schema-locations 顺序加载全部脚本。多实例首次升级请执行[集群部署检查](teamops-cluster.md)。团队脚本为增量 DDL，重复启动可复用已有数据。升级后重启同版本验证。先验证一名普通成员、一名部门经理和一个独立验收人，再开放前端。
4. **边界**。生产使用 FINFLOW_RELEASE_MODE=hosted、FINFLOW_AUTH_ENABLED=true、FINFLOW_AUTH_SECURE_COOKIE=true、独立高强度管理员密码与至少 48 字符随机 FINFLOW_AUTH_JWT_SECRET，入口只走 HTTPS。Worker、数据库、对象存储、管理端点和浏览器调试端口仅内部可达。限制代理上传大小、请求速率和执行并发。真实部署前核验 Cookie、跨域、日志脱敏和密钥轮换。
5. **模型和外发**。团队文本模型默认关闭，录音默认保留 30 天。外部模型路由、数据处理协议、音频同意和保留策略由组织核准。外发邮件仅在配置批准清单后启用，详见[通知运维](teamops-notifications.md)。默认不上报团队信息给第三方。
6. **观测**。内部采集 /actuator/health、/actuator/metrics、HTTP 4xx/5xx、连接池等待、组织写锁等待、慢查询、队列积压、通知失败、Worker 耗时与存储用量。按 tenant_id、request_id、活动版本或工具 correlation_id 定位。避免记录原文、文件、登录令牌或邀请地址。通知积压、连续扫描失败、验收文件校验失败和备份失败需要配置告警接收人。
7. **回退**。失败时先停写，保全异常数据库和日志。可兼容时回切旧应用并保留新增表。需要恢复时把 `pg_dump -Fc` 的文件用 `pg_restore --exit-on-error` 恢复到新空库，配套恢复相同时点的对象和连接密钥。在隔离环境核对版本、内容摘要和权限后切换。备份后已有业务写入的场合先对账补偿，禁止直接覆盖在线库。

### 验收记录与剩余问题

| 范围 | 状态与可复核依据 |
| --- | --- |
| AC-01、02 组织与项目 | 已通过目录、汇报关系、跨部门隔离、成员变更、里程碑测试。TeamOrgTest 含千人目录、批量入组和项目成员用例 |
| AC-03 至 07 任务闭环 | 真实 Java 服务、数据库与多浏览器会话通过。非法流转、拒领、退回、拆分依赖、交接、延期和版本冲突另有集成测试 |
| AC-08 至 10 会议 | SRT 原文、时间、版本、片段引用、草稿隔离、模型降级及实际英文 Whisper 转写已验证。中文识别准确率、多人说话人分离和外部模型质量未通过企业样本验收 |
| AC-11、12 通知 | 重复扫描 251 个任务得 502 条站内通知，已验证去重、权限回收、提醒升级及邮件队列重试。邮件传输仅用本机回环，未实际外发 |
| AC-13、14 管理查询 | 状态与部门下钻、项目和个人范围、风险、简报、来源及明细对账已测。自然语言支持明确词汇和可见名称，含糊范围要求选择。未覆盖任意经营问题 |
| AC-15 至 17 安全、审计和重试 | 两个租户、同组织不同部门与同项目角色、个人副本下载、撤权及请求重放已测。工具调用、成员角色变化、任务动作和证据下载可追溯。完整的企业审计检索界面仍待实现 |
| AC-18 恢复 | 在 PostgreSQL 17.5 上整库导出并恢复到新库，重启 API 及重跑五项浏览器验收。恢复前后 29 个组织、2,043 条任务、8,196 条活动、6 场会议一致。任务 ID、状态和版本的有序摘要一致，缺失最新活动及孤立通知各 0 条，3 份文件副本长度和 SHA-256 全部匹配。未演练生产密钥、云对象存储和整个集群故障切换 |
| 个人与团队协作 | 五项真实 Chromium 脚本均通过，含 320 / 390 像素窄屏。新账号首次建个人项目、旧草稿保留、单独未发送对话、回到原任务、CSV 版本冻结、无关成员拒绝下载和实时验收。脚本确认本次草稿没有模型发送请求 |
| 分页与负载 | 本机双登录、4 个写线程经 HTTP 提交 1,000 条不同任务用时 27.55 秒。8 个读线程核对 100 页的总数、每页数量及任务 ID 集合。P50 为 82 毫秒，P95 为 121 毫秒。指标仅代表本次测试 |
| 分层管理 | 真实 API 在本机先通过 100 账号、10 部门、90 项任务。扩大规模后发现同一网关下成功的激活请求也占用失败额度，导致 HTTP 429。已修正为只保留未完成及失败请求的计数，成功只释放自身预留。重测 1,000 个新账号，10 位经理各自派发 99 项。每个执行人读到自己唯一的待认领任务，各自认领、更新、提交。经理验收后 990 项全部完成、个人待办清空、领导总数一致、跨部门详情 10 次全部拒绝。激活最多 6 个并行请求，业务最多 12 个，全程 104.6 秒。没有模拟千人同时在线 |

### 企业协作增量验收

本轮以 `f8aeb73` 的个人工作流和任务 CLI 为合并基准。以下均为本地隔离验收，真实厂商和生产环境的验证另见[内网联调清单](teamops-agent-handoff.md)。

| 范围 | 通过的检查 |
| --- | --- |
| Java | `Enterprise*Test,Team*Test` 75 项，其中包含一个存储测试。增加撤销指令后复跑 9 项日程测试和 3 项独立任务 CLI 测试。Java 21 打包成功 |
| PostgreSQL | 独立临时数据库 74 项，覆盖日程覆盖与重放、发言授权、配对、权限回收、可靠外发、进度回传和团队工作流 |
| Web | 191 项 Node 测试、类型检查和生产构建。生产包仍有第三方模块及大文件警告。Chromium 验证个人和团队快捷入口的应用清单 |
| SDK 与部署 | 17 项企业桥接测试及 9 项 WeTask MCP 清单测试。使用回环 HTTPS，未对厂商执行操作。Compose 叠加配置只增加 Java 策略 Secret 与环境路径，不新增公开路由 |
| API 与双账号 | 真实 Spring Boot JAR 在隔离 H2 库重启、审批、回执、重放、权限与进度验收通过。Chromium 下 1360px 主持人和 360px 成员通过群配对、周期绑定、自动派单、会前简报、加密分享、浏览器遮盖、65% 进度、阻塞协调、恢复、提交和独立验收。领导端无需手动刷新 |

最新独立打包副本在本机 H2 隔离库复测分层管理，1,000 个新账号、10 个部门、990 个工作项。执行人逐个认领、报 70% 并提交，领导视图核对总执行进度、零验收和每个经理的 99 项个人待验收。全部通过后待办清空，10 次跨部门访问均被拒绝。业务请求最多 12 路并行，本轮用时 82.2 秒。此结果仅验证分层业务，不代表千人并发容量。

合并后定向重测初版曾失败的 AssistantLongTextTest、AssistantFlowTest、BrowserWorkOutcomeTest 和 ToolCatalogContractAuditTest，连同 WorkflowFlowTest 共 133 项通过。以下全仓结果保留为初版历史记录。增量版本未再做 Java 和 Python 的全仓回归。

### 初版自动化测试与基线差异

| 环境 | 结果 |
| --- | --- |
| 前端 | 干净基线 148 项，本次 177 项通过。vue-tsc 对应用配置的严格检查与 Vite 生产构建通过，仍有第三方包和大块体积警告。仓库没有独立 lint 命令，使用 git diff --check 核对补丁 |
| Java 专项 | Maven package 跑 39 项，含 33 项团队核心测试、真实语音集成测试、S3 客户端本机回环测试及 4 项数据密钥测试，零失败零跳过。限流改动后另跑账号、限流、个人待办与交付相关的 17 项，全部通过，含重复覆盖 |
| PostgreSQL | 独立临时集群执行 33 项，全部通过。浏览器另连运行中的 Spring、PostgreSQL 与 Vite，使用真实账号会话 |
| Java 全仓 | 变更前单进程 561 项有 6 个失败、1 个错误、1 个跳过。并行基线多出 WorkSharingServiceTest 时序失败。加上个人协作后、最后一轮限流调整前并行回归 597 项，6 个失败、1 个错误、1 个跳过。未通过项与单进程基线同名，涉及 AssistantLongTextTest 四例、AssistantFlowTest、BrowserWorkOutcomeTest 和 ToolCatalogContractAuditTest。合并后定向复测见上方记录 |
| Python 全仓 | 安装完整浏览器依赖后基线通过 829 项。本次通过 830 项，另有 17 项失败、1 项跳过。失败列表与基线相同，涉及当前运行环境的 Chromium 沙箱启动限制。未关闭安全隔离。解析与上传相关专项 38 项通过 |

### 历史交付估算

下表保留初版的估算与依赖。草稿续改、忙闲、转派、模型辅助评估、站内综合简报、项目规划、审计和服务端转写续跑已在后续版本实现。当前能力与部署边界请以[验收清单](teamops-review.md)为准。

| 优先级与范围 | 状态、依赖、风险、估算和完成条件 |
| --- | --- |
| P0 · 现有回归与发布前检查 | 部分完成。依赖可用的隔离浏览器运行器、现有个人工作流与工具契约维护人。约 3–6 人日，重新核对个人助手调用、审批冲突、自动化结果状态与工具用例，全仓回归通过后再放量 |
| P0 · 上线验证 | 未执行生产部署。依赖预生产集群、真实并发形态、备份密钥和持久化存储。约 4–8 人日，验证高峰读写、长连接、队列重启、单组织锁等待、完整灾备和告警。登录限流按实例计数，网关还需全局策略 |
| P0 · 会议和邮件 | 企业验收受配置限制。依赖获准中文语料、合规模型与受控测试域。约 3–6 人日，抽样核验识别、责任人和相对期限准确率，验证原录音与转写保留、投递失败和撤权抑制。复杂说话人分离和中断转写自动续跑仍待实现 |
| P1 · 组织和 Agent 增强 | 部分完成。独立指定、候选推荐、单次和周期日程项目关联、基于主持人明确授权的规则派单已交付。现已接入独立核验的证据进度。忙闲日历、独立转派申请和 AI 评估字段尚未接入。约 8–15 人日，需组织政策、日历接口和人工复核样本。不得以模型结论自动验收或评分 |
| P1 · 统一身份与审计 | 尚未接入企业 OIDC 和目录同步。约 5–10 人日，依赖身份源和租户映射。验证离职撤权、批量角色审批、会话失效及审计查询导出。交付副本仍需企业保留和外部安全扫描策略 |
| P2 · 多源简报 | 部分完成。已支持可追溯的任务汇总、项目会前简报和手动复制。邮件、聊天、Git 和其他业务系统未作为简报的自动读取来源。约 8–15 人日，依赖数据授权、事件去重与收件人审批，验收口径需逐来源对账 |
