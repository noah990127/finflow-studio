# Nexus studio

**[内网 Agent 任务书 · 升级、全场景验收与修复](docs/teamops-workbench-agent.md)** · [32 项实现范围与边界](docs/teamops-workbench-readiness.md) · [Office 原件共编与关页通知](docs/teamops-workbench-round4.md) · [第三轮功能和升级](docs/teamops-workbench-round3.md) · [第二轮专项验收](docs/teamops-workbench-round2.md) · [首次迁移企业适配](docs/teamops-site-agent.md) · [站点升级说明](docs/teamops-site.md)

Databuddy 支持个人和团队两种工作方式。在个人工作台，用户提出目标、提供资料并检查成果，Agent 安排业务工序、调用工具和生成文件。团队通过同一条任务协调分工、进展与验收。

需要从多份资料开始时，点个人工作台的「场景起草」。审核初稿可在[成果画布](docs/assistant-canvas.md)直接改写并恢复版本。通过[常用流程](docs/teamops-playbooks.md)提交团队标准、在任务里[交接给同事](docs/teamops-handoff.md)，负责人可在简报查看[AI 成效](docs/teamops-impact.md)。内网升级请阅读[工作台验收记录和部署交接](docs/teamops-workbench-release.md)。

首次使用可按[个人与团队快速上手](docs/workbench-quickstart.md)从一个目标、一份资料或一条待办开始。在个人或团队页点[桌面助手](docs/teamops-device-install.md)即可下载、连接或管理本机。工号和电脑只配对一次，各团队按当前权限调用。通过[工作账号接入](docs/teamops-work-accounts.md)复用员工本机 WeLink 和企业托管的 WeTask 个人授权，个人页可直接查会议与待办。团队工作台里按 Ctrl/⌘ + K 即可找人、找任务或打开「绑定例会」「我的周报」等操作。

个人助手输入 `@` 选择或自定义 [AI 成员](docs/workbench-quickstart.md#用-ai-成员分工)，勾选「用工具完成」可以核算数据、[交叉核对最多 4 份指定资料](docs/crew-tools.md)、[使用本机浏览器并同时交付 Excel 明细、PPT 汇报等多份成果](docs/teamops-crew-tools.md)。[自主完成网页目标](docs/browser-desktop.md#只说目标)可在员工电脑上根据页面内容规划、搜索、翻页、填写及批量传输文件。单份最高 64 MiB，上传和下载各最多 10 份、各累计 128 MiB。拟稿填入、覆盖、上传和提交由本人在电脑上确认。团队任务负责人可在个人待办或团队任务详情点「委派 AI 成员」，在个人「AI 待处理」里核对成果，提交后由验收人在原任务上判断。AI 执行步数仅本人可见。管理员只需[配置站点模型](docs/teamops-model-configuration.md)并核对团队权限。

在「AI 成员协作」中保存[常用系统与技能](docs/crew-systems.md)，以后只需描述目标。AI 成员可按需查询内网网站、已发布纪要和本人 WeTask 待办，复用成功流程。重要操作仍需本人确认，WeTask 自动分配需单独授权。

## 团队工作台

[四种协作场景与验收](docs/teamops-collaboration-gaps.md)包含零散消息起草、项目做法复用、转派返修、前置交付跟进的操作步骤和边界。

[十人团队上线复审](docs/teamops-release-acceptance.md)给出进度冲突、模糊交办和错误交付的处理步骤与验收命令。

[三种岗位的一天](docs/teamops-day-review.md)从早会、个人交付和 AI 接手开始。员工从「今天先做」处理任务并找回上次的工作，主管在「今日」看待拍板事项和 AI 参与待验收的成果。报告可以编辑成私人副本，团队方法由本人整理、主管审核后复用。

主管在「今日」查看[团队分工](docs/teamops-workload.md)，从求助和进度异常直接跟进。团队与个人的[日报和周报](docs/teamops-agent-reports.md)可查来源、复制和下载。会后按[纪要技能与邮件验收](docs/teamops-minutes-skill.md)核对决议、负责人、时限和待确认事项。

升级部署可按[从统一登录到任务验收的实施与回归清单](docs/teamops-rollout.md)操作。

多实例部署请先读[集群部署与故障恢复](docs/teamops-cluster.md)、[千人并发验收](docs/teamops-capacity.md)和[工作台性能与运行监控](docs/teamops-production.md)。[个人与团队协作审计](docs/teamops-ai-native-review.md)说明个人草稿、正式交付和业务目标的区别。

**从一个目标开始**。管理者点「定目标」核对分工并一次派发，成员在个人待办处理同一条任务。执行跟踪汇总交付与退回，验收后可把复盘保存为项目方法。详见[从目标到验收与复用](docs/teamops-execution.md)。

[日常用法和场景清单](docs/teamops-review.md)按领导、负责人和执行人说明怎么用，逐项列出原方案 18 个场景的验证结果和缺口。

- [从今日重点开始](docs/teamops-today.md)。查看上次回顾后的变化、交办风险、待决策和项目目标。成员可在个人工作台准备交付物，按证据核验阶段，复用经审核的项目方法。
- 管理员从「团队工作台」进入 `#/team`，创建组织并添加同事。可按需设立部门、团队和项目，指定分层负责人。个人账号可加入多个组织。
- 领导写一句安排或上传会议记录，核对行动建议再派发。管理概览优先展示待决策事项和风险，点开可以查任务、责任人和依据。
- [WeTask 项目中的正式派单会自动建单](docs/teamops-wetask-automation.md)。个人工作台打开时同步本人跨项目待办，已关联的工作只显示一次。未接入项目的工单也能[在个人工作台直接办理、委派 AI 成员和提交成果](docs/teamops-wetask-personal.md)。按组织开启[自动分配](docs/teamops-wetask-personal.md#让-ai-自动接手)后，关掉网页后仍可匹配成员、[按需查询授权资料并生成 Word、Excel、PPT 或 PDF](docs/teamops-crew-tools.md)，自动回写进度，等本人审核再提交。
- 成员从个人页「我的待办」（未开启时为「团队待办」）认领、反馈、提交，也可让个人 Agent 准备工作。团队只收到本人确认的任务更新和成果副本。验收通过后，任务从个人待办移出。
- WeLink CLI 仅在用户自己的电脑执行。内网 Agent 可按[本机 CLI 适配任务书](docs/teamops-welink-cli-intranet.md)接入公司客户端。按[桌面助手部署说明](docs/teamops-devices.md)启用「WeLink 助手」。员工[配对自己的电脑](docs/teamops-device-install.md)时可选择登录桌面后自动在后台运行，或仅本次前台运行。服务器不启动 WeLink 或接收其登录凭据。详见[内网 CLI 协议](local-agent/CONNECTOR.md)。
- 在本机 WeLink 周期绑定项打开[会后自动处理](docs/teamops-device-install.md#周期会议只授权一次)，授权后由员工电脑发现已结束且转写就绪的场次，生成私人纪要和行动项。可另行授权基于企业核验的主持人发言自动派单。
- [WeTask 企业项目模式](docs/teamops-wetask-workspace.md)支持从本人目录接入、远端建改项目、归档后删除和关联任务的双向进度。内网适配提示和验收步骤见同一文档。
- 负责人在「项目 → [项目连接](docs/teamops-project-connections.md)」绑定单次或周期会议、WeLink 群和 WeTask 项目，设置会后派单及个人提醒。请阅读[企业接入与隐私边界](docs/teamops-enterprise.md)和[内网 Agent 实施任务](docs/teamops-agent-handoff.md)。外部连接默认关闭。
- 运维与开发请先读[审计与复用清单](docs/teamops-audit.md)、[协作设计、接口及验收记录](docs/teamops.md)、[会议与录音](docs/teamops-meetings.md)和[通知与督办](docs/teamops-notifications.md)。升级前备份，特别检查历史共享表及 hosted 模式下的数据源凭据。

## 企业任务连接

内网部署可按[任务 CLI 接入与验收说明](docs/task-cli.md)对接企业任务系统。默认关闭，建议先在测试空间开通只读查询。

## 当前能力

- 一个项目可包含多个原生工作流；在原工序上分享给指定账号，接受自然语言输入，复用固定执行、输入快照、技术归档和资源预览。个人项目中的通用 Excel 工具支持受限行更新和版本冲突保护。见[原生工序分享验收](examples/cases/meeting-collaboration/README.md)。
- 默认展示成果，工序与资料明细按需展开；共享对话区分提问与执行，只读成员可查询，个人对话互不混杂。通过通用成果契约表达持续维护的成果或每轮独立产物，复用现有预览组件。实现边界与验证见[前端说明](frontend/README.md#对话与成果优先)。
- 项目来源目录、原生 Markdown 预览与编辑、网页资料阅读和在线 Office 文件查看。
- 业务工序按用户检查的成果组织，技术片段与辅助材料不抢占主成果展示。
- Codex CLI / OpenCode CLI 任务运行时切换，结构化工具契约、审批、审计、流式进展与中止。
- 固定版本重复执行：输入可以更新，已发布 SQL、提示词或工具逻辑不因重跑自动改写；改逻辑时生成新版本。
- 已发布实现归档为固定版本资源，执行前校验内容；逐步骤记录输入版本、代码校验值和结果，技术资源默认隐藏，可在技术详情下载。浏览器脚本从资源库加载，后台只补归档、不重做外部操作。
- SearxNG 搜索、网页读取与快照、结构化数据处理，以及报告、文档和演示文稿输出。
- 独立浏览器执行服务：用户登录、Agent 操作、对外操作确认与结果核验。已验证固定工序支持持久化自动调度。

## Web 实时浏览器

独立的远程浏览器场景支持执行槽与 noVNC 中间画布，见[部署与扩容指南](docs/browser-remote-view.md)。个人网页操作和 AI 成员访问常用网站均需员工本机的桌面助手，离线时不会改用远程浏览器。

## 工序自动调度

- 在「我的工作」的执行按钮旁点击时钟，设置单次、每日、每周、间隔或高级 Cron，并选择时区。也可向 Agent 明确提出设置或暂停调度；启用自动执行需要确认一次。
- 仅工作所有者可为当前通过验证的固定版本启用。到期读取最新绑定资料，复用固定执行队列；版本变化后须重新绑定，不会自动执行未经验证的版本。
- 调度与派发记录存储在数据库，支持单次成功自动结束、历史查询、暂停。周期任务忙时跳过当次，单次任务等待空闲，不重叠执行；补偿恢复不批量补跑过期时间点。可能已产生外部写入的失败暂停，不盲目重复。
- 多个服务可共用 PostgreSQL 调度。触发记录、执行队列和下次时间一起提交。停机期间不执行，恢复策略见[多实例调度](docs/teamops-scheduling.md)。
- 真实验收：`worker-python/.venv312/bin/python scripts/verify-work-scheduling.py`（隔离模拟订单数据，实际自动触发 SQL 汇总，不使用外部系统）。

## 固定工作流可靠执行

- 同一工作流的多次提交进入持久化队列，每轮保留独立输入与提交人，最多等待100轮；支持取消自己的排队提交。
- 同项目内涉及共同资源的写入串行执行，排队的 Excel 写入在实际开始时读取最新台账。原有版本冲突检查继续生效，不覆盖队列之外的人工修改。
- 失败或中止后可从未完成步骤继续，复用已完成产物，保留父执行与历史记录。结果不明确的浏览器或数据写入禁止自动重放，先核验后再处理。
- `implementation.checks` 支持非空文件、文本包含、JSON字段存在和JSON值相等检查。逐步检查失败会阻断下游。界面单独显示成果检查状态，未配置检查不表示业务验收通过。
- 未开始的队列可由其他节点领取。已开始的执行由持有有效租约的节点负责，失联后等待人工核验，旧节点迟到的结果不能改写终态。详见[固定工序与助手执行](docs/teamops-fixed-runtime.md)。
- 真实模型自动建流验收：`worker-python/.venv312/bin/python scripts/verify-agent-workflow-lifecycle.py`。需先启动 API、Worker 和 Agent CLI；可用环境变量 `FINFLOW_TEST_USERNAME` / `FINFLOW_TEST_PASSWORD` 提供测试账号。脚本仅创建隔离模拟项目，通过 Agent 建流与修改，再检查固定版本复跑和真实成果，绝不预置流程定义。失败报告保留请求编号，网络结果不明时不自动重发。

## 文档导航

| 模块 | 说明 |
| --- | --- |
| [前端](frontend/README.md) | 简约交互、人工操作条、构建与验证 |
| [Java 后端](backend-java/README.md) | 工具契约、业务工序、授权与密钥 |
| [Python Worker](worker-python/README.md) | CLI 运行时、搜索、文档与测试 |
| [浏览器执行](worker-python/app/browser_runner/README.md) | 授权边界、登录接管、编辑器和诊断 |
| [独立浏览器 Agent](worker-python/app/browser_agent/README.md) | browser-use + 官方 A2A SDK，任务委派、原地接管与取消 |
| [PPT 渲染](worker-python/app/ppt_skills/README.md) | 内容规划、模板和格式限制 |
| [历史本体台账兼容说明](docs/auto-ontology.md) | 历史数据、模型及发布记录（不作为新任务入口） |
| [部署指南](docs/Docker%20部署指南.md) | Docker、持久卷与离线部署 |
| [演示案例](examples/cases/README.md) | 脱敏数据与历史兼容性样例 |

## 本地启动

准备 JDK 21、Maven、Node.js/npm、Python 3.12，以及 Docker 或 Colima。按 `.env.example` 创建本地 `.env`，替换默认密码与所有示例密钥；不要提交 `.env`。

```bash
python3.12 -m venv worker-python/.venv312
worker-python/.venv312/bin/pip install -e './worker-python[dev]'
worker-python/.venv312/bin/python -m playwright install chromium
npm --prefix frontend install
```

配置所选 CLI 的可执行路径、登录或模型提供方后启动：

```bash
./scripts/start-local.sh
```

| 服务 | 本地地址 |
| --- | --- |
| 工作台 | http://127.0.0.1:5174/ |
| Java API | http://127.0.0.1:8080/ |
| Python Worker | http://127.0.0.1:8001/ |
| Browser Runner（可选） | http://127.0.0.1:8002/ |
| ONLYOFFICE | http://127.0.0.1:8082/ |
| SearxNG | http://127.0.0.1:8888/ |

日志与进程号位于 `.run/`。脚本复用健康服务；修改代码或环境后需重启对应服务，健康不等于已更新。停止本地应用用 `./scripts/stop-local.sh`。浏览器服务重启会丢失内存登录会话，先核验未完成的对外提交再重启。

## 模型与运行时

个人与团队对话共用[工作台 Agent](docs/teamops-agent-chat.md)。站点选择 **Codex CLI** 或 **OpenCode CLI**。个人会话默认「跟随工作台」，也可单独指定已部署的 CLI，下次提交生效。正在执行或等待确认时不能切换。团队使用站点默认模型和当前成员获准的工具。项目管理者可在[团队对话](docs/teamops-agent-chat.md#在对话中管理例会)中说「把今天的研发周会绑定到星云项目并开启自动纪要」，核对后一次确认生效。个人工序的补充需求直接进入原工作对话，不要求手工绑定 `request` 输入。共享工序继续使用已发布的输入和权限范围。

Worker 的 `AGENT_RUNTIME` 统一选择[站点模型](docs/teamops-model-configuration.md)。会议纪要、项目规划、进展评估、决策草案、AI 成员、通用文本和新固定工序复用这一配置。模型推理不带外部工具，工作台按当前身份、业务权限与确认状态决定哪些操作可以执行。

```dotenv
AGENT_ENABLED=true
AGENT_RUNTIME=codex-cli
CODEX_CLI_PATH=codex
# 如需在界面切换 OpenCode，另外配置：
# OPENCODE_CLI_PATH=opencode
# OPENCODE_MODEL=提供方/模型
# OPENCODE_PROVIDER_CONFIG=/path/to/approved-provider.json
```

这里指 Codex CLI 和 OpenCode CLI，必须预先安装并能由服务运行账号调用。WeLink CLI 只安装在员工电脑上。公司环境须提供批准的 CLI、模型配置与依赖镜像；桌面登录态不会自动进入容器。CLI 不可用时排查具体错误，不依赖自动切回旧助手。已经发布的固定工序仍验证原模型快照。

自定义模型设置、数据源凭据由后端管理。默认密钥文件包括 `backend-java/data/agent-model.key` 和 `backend-java/data/data-connection.key`；迁移时和数据库一起安全备份，不能推送 GitHub。默认账号和示例密码仅供本地演示。

## Agent 业务梳理技能

业务知识建模不再作为独立工作台功能。用户上传制度、表格、流程资料或会议记录后，在全局 Agent 直接提出目标，例如：“根据这些资料梳理采购审批业务，输出业务流程图、业务缺口报告、业务梳理报告”。Agent 按需加载 [业务知识建模技能](worker-python/skills/business-knowledge-modeling/SKILL.md)，遵循证据驱动的方法，复用通用资源读取、业务工序、固定执行与 Markdown 预览能力。

完整梳理交付 `业务流程图.md`（包含 Mermaid 流程图）、`业务缺口报告.md`、`业务梳理报告.md`。用户可补充资料、确认业务缺口并要求更新成果。历史本体/台账数据和接口保留以兼容已有项目，但新任务不再依赖专用台账、审核或发布流程。

真实模型验收：`worker-python/.venv312/bin/python scripts/verify-business-knowledge-skill.py`。脚本使用隔离合成材料验证首次生成、源资料更新后重跑、三份文件和历史版本，不预置工序定义。

## 浏览器人工操作

本机可见窗口需设置 `BROWSER_RUNNER_ENABLED=true`、`BROWSER_INTERACTIVE_HEADED=true`，并配置同一个足够长的随机 `BROWSER_RUNNER_TOKEN`。它是服务间令牌，不是用户授权或网站登录凭据。

1. 在项目对话中提出任务，首次连接网站由用户授权。
2. 在打开的网站窗口完成登录或人工操作。
3. 回到当前对话，在输入框上方点击 **“我已完成，继续执行”**。平台交还控制并继续原任务，无需另外输入消息。
4. Agent 检查页面并处理内容；发送、提交等对外操作仍需确认。
5. 提交后核验结果。结果不明确时允许查看记录，但禁止盲目重发。

按钮只显示当前对话关联且处于人工接管状态的连接。网站授权弹窗用于连接管理、撤销和审计，不是正常继续任务的主要入口。可见浏览器接管目前面向本机单用户；远程部署需另建受保护的人工操作通道。

## 验证

```bash
./scripts/verify.sh
node --test frontend/tests/*.test.mjs
```

统一脚本运行 Java、Python、前端构建和空白错误检查。浏览器测试使用本地模拟网站，不向真实邮箱发送邮件；依赖外部模型或系统软件的可选测试可能跳过。点击成功或 Agent 声称完成，不能代替真实产物与业务结果校验。

## 部署与数据安全

### 本次开发快照验证（2026-11-19）

本次是 `dev` 开发快照，不是全量验收通过的发布版本：

| 检查 | 结果 |
| --- | --- |
| Java 全量 | 306 项，7 失败、1 错误、1 跳过 |
| Python 全量 | 258 通过、2 失败、1 跳过 |
| 前端单元测试 | 78 通过、3 失败 |
| 前端类型检查及构建 | 通过 |
| Git 空白检查 | 通过 |

待处理项包括 Java 工序标题断言、任务中止状态、搜索测试和批量删除事务锁；Python 技能边界说明断言与 PPT 页数预期；前端审批模板、文档复核和旧执行详情文案断言。失败原因仍需逐项复核，不能一概视为测试过时。浏览器局部回归和模拟交互通过不代表这些全量问题已经解决。

```bash
docker compose up --build -d
```

Compose 与桌面环境不是等价运行时，详见部署指南。离线环境提前提供批准的包、CLI、镜像、字体、浏览器与模型服务，并配置企业数据源和网络策略。不要直接公开 Worker、Browser Runner、调试端口或默认凭据。

`.run/`、`artifacts/`、本地数据库、浏览器状态、密钥及个人资料不属于源码发布内容。保留所有模板与示例的上游许可证。
