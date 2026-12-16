# TeamOps 多实例部署与验收

已有内网适配时先阅读[独立站点与产品升级](teamops-site.md)。下文涉及直接 Compose 调用的示例适用于手工编排。站点工具托管的项目请统一使用该工具部署，避免遗漏私有挂载。

个人工作台和团队视图共用任务、权限和正式进展。验收人依据已提交版本作决定。AI 成员的中间成果保存在个人项目。负责人可以授权自动提交，系统遇到需核对的材料或数字时会把成果放回「AI 待处理」。见[快速上手](workbench-quickstart.md)和[资料核对](crew-tools.md)。

## 上线前准备

1. 先核对 [数据库启动与表格恢复](teamops-cluster.md)、[固定工序](teamops-fixed-runtime.md)、[普通工作流和定时任务](teamops-scheduling.md)与 [AI 成员](crew-runtime.md)。停发新执行，排空运行中作业，备份数据库、授权配置、文件和密钥，核对已发出的外部请求。第一次升级必须停止旧版所有实例，旧版启动逻辑会误处理其他节点的运行。
2. 准备 PostgreSQL 同一可写主库、同一个 schema、共享的持久化成果存储和统一签名密钥。建议用 PostgreSQL 17，在 JDBC URL 里显式指定自定义 schema。数据库代理要支持会话级连接。数据连接密钥、模型密钥、身份和存储策略须相同。恢复时把对应密钥和文件一并恢复。禁止将生产密钥提交到仓库。
3. 对照 [内网 Compose](../docker-compose.internal.yml) 和 [配置模板](../deploy/internal/env.example) 准备独立的受保护配置。先以一个新版本实例完成增量建表、历史数据核对、文件读写和密钥验证。随后将 `STUDIO_API_REPLICAS` 设为 2，再运行同一部署命令。启动前后检查具体副本的日志、调度游标、在途任务和版本。网关、前端和后端需要一起升级。

```bash
docker compose --env-file "$STUDIO_ENV" -f docker-compose.internal.yml config --quiet
docker compose --env-file "$STUDIO_ENV" -f docker-compose.internal.yml up -d --build --wait
docker compose --env-file "$STUDIO_ENV" -f docker-compose.internal.yml ps
```

内网 Compose 使用同一 Docker 主机、共享卷、MinIO、PostgreSQL 和容器 DNS。网关使用 Nginx 1.29 的动态解析，按活跃连接分流。连接数按客户端和上游两侧计算。前端容器每个工作进程允许 8192 条连接，Compose 将文件句柄上限设为 16384。建议在 TLS 入口限制异常请求和上传量。不要对已发送的写请求做无条件代理重放。

多台主机部署时，使用集群服务发现或负载均衡器替换 Docker 内置 DNS，给每个副本独立临时目录和缓存。使用统一挂载的密钥和对象存储。依赖本地浏览器进程、设备或 Office 回调的能力要分别核对其会话归属、路由和失联恢复。多个 Java 副本无法消除数据库、网关、对象存储或推理服务的单点故障。

## 容量和实时性

- [千人基准](teamops-capacity.md)分别统计首屏、热读、写后读、版本、角标、管理者和同一组织内的集中写入。个人待办页面在前台展开时约每 3 秒同步，收起后约每 6 秒核对角标。可见但失焦时分别延长至 5 秒和 8 秒，均有上下 10% 的随机错峰，出错后逐步延长。隐藏的标签页暂停刷新。网络恢复或切回页面会立即核对版本。响应延迟不包含等待下次轮询的时间。
- 个人页使用 `GET /api/teamops/inbox` 的 `watch=true` 与 `since` 做条件刷新。只有责任人、没有额外职责或委派的小队列可按任务与目录版本、日期、期限计算变化。超过 128 项、有代理验收、其他角色、未结决策或 AI 委派时使用更宽的版本。查看任务详情也使用宽版本。HTTP 204 表示当前视图不变。切换筛选、页码、打开待办或写后刷新时不携带旧版本。每次请求都复核可用账号和当前成员身份，响应禁止缓存。
- PostgreSQL 12 及以上在同一快照内汇总管理指标、分层和分页 ID。单任务无附件的认领、上报、阻塞等允许并行，提交时才分配组织版本。验收、转派、权限变更和跨任务操作仍需互斥。同一请求重试须保留账号、请求编号、正文和版本，版本冲突请先获取最新任务。
- 默认每实例数据库池上限 `STUDIO_DB_POOL_SIZE=10`，任务写入口占用最多 7 个执行名额，剩余连接供读取和其他后台作业竞争。按副本数计算总连接上限。每实例 `FINFLOW_TEAMOPS_MAX_PENDING_TASK_WRITES=1500` 包含排队和执行中的创建、任务动作请求。等待上限 `FINFLOW_TEAMOPS_TASK_WRITE_WAIT_MS=22000`。排队期间不占业务数据库连接，超限返回 HTTP 503 和 Retry-After。数据库暂时无法核验会话同样返回 503，避免误退出。不要通过增加副本无限放大连接池或模型并发。
- 通过受限运维网络采集 Actuator metrics。检查 `teamops.writes.active`、`teamops.writes.outstanding`、`teamops.writes.wait`、`teamops.writes.rejected`、`hikaricp.connections.pending` 和 HTTP 503 比例。持续拒绝时先查数据库等待、热点组织写入、对象存储和 CPU 限流。指标不含员工或任务标识。不要向公网开放管理端点。

## 本次实测结果与使用范围

千人压测与双进程故障验收的后端 JAR 校验值以 `0583ed46` 开头，完整值和详细分位数见[压测报告](teamops-capacity.md)。以下是同一台 4 核机器上两种配置的观测值，包含客户端排队和响应校验耗时。两个进程共用 CPU 配额，部署时需按各节点的实际资源再选副本数。

| 项目 | 单实例 P95 | 两实例 P95 |
| --- | ---: | ---: |
| 1000 名成员首次打开个人待办 | 1267 毫秒 | 1304 毫秒 |
| 1000 名成员重复读取个人待办 | 676 毫秒 | 561 毫秒 |
| 27 位管理者重复读取任务汇总 | 130 毫秒 | 144 毫秒 |
| 1000 名成员同时上报不同任务 | 1693 毫秒 | 1916 毫秒 |
| 1000 名成员无变化时检查角标 | 287 毫秒 | 306 毫秒 |

两种配置合计 88,894 个计时请求，均通过预期状态和业务校验，包含预期的跨部门拒绝。每种配置再现了三个交错读写轮次，每批 20 人写、20 人读、1 位管理者查看汇总。单人变化时，受影响的本人收到新的角标，其余 999 人收到 204。检查脚本使用下文示例预算通过，并能拒绝被截断的结果或超过延迟预算的运行。单独的 Java 回归覆盖 PostgreSQL 80 项、H2 188 项，测试范围有重叠。前端生产构建及 323 项测试通过。

Chromium 在 1280 像素桌面和 360 像素手机视口连接实际后端与文件 Worker。本机 Qwen2.5-1.5B-Instruct 量化模型通过个人与团队多文件场景，核对了个人的 7.25 差额、团队的 1.25 差额和最终 Word、人工验收及跨账号隔离。0.5B 模型曾在团队场景给出无效工具格式，系统停止执行。另一轮模型只输出了操作代码，没有提供已核验的结果。后续增加了本步工具结果核对，以及自动提交前的代码检查。交付时请区分“正文写了结果”和“工具实际执行”。切换模型、改提示词或切换工具策略后，按[模型和工具验收](crew-tools.md)复测。低风险的文本工作与要求精确回执的业务操作应分别验收。

后续的 AI 交付检查构建以 `07391261` 开头。对比两个包内的条目，变更仅限 `AgentCrewRuns`、`CrewDeliveryReview`、`CrewWorkExecutor` 和相关内部类。该构建的 AI 相关回归通过 H2 53 项、PostgreSQL 61 项，复测了双进程定时调度和下方完整 AI 成员场景，包含模型实际发起合计请求、收到工具回执和正文引用结果。没有在此包上重跑千人压测，发布时应对实际交付包执行下方脚本。

本机实测未经过生产 TLS 入口或跨机器网络，未覆盖长时间持续满负载、数据库主备切换和千人同时推理。模型、文件转换、浏览器和外部连接器需要独立限流。扩容时先看连接池、数据库和各执行队列的实际等待，保持用户登录和查询可用。

## 复测 AI 成员

在隔离测试机准备支持文件解析、Word 生成和固定模型的真实 Worker，以及其使用的本机推理服务。将下文的地址和 Chromium 路径改为本机实际值。脚本使用随机账号、临时库和测试文件。两个服务地址必须是回环地址。不要在发布检查中改用静态模型响应。

```bash
python scripts/verify-agent-member-work.py --chromium /usr/bin/chromium \
  --worker-url http://127.0.0.1:17496 --model-url http://127.0.0.1:17495/v1 \
  --check-project-tools --check-multiple-sources --check-calculator
```

要求个人和团队交付都能核对源版本、数字和文件内容。模型自主调用计算器的步骤必须既有实际工具回执，正文也保留准确数值。另一次去掉 `--check-multiple-sources` 可覆盖单文件路径。执行前请安装 Python Playwright 和脚本依赖。

## 可复测的故障场景

在隔离的 Linux 测试机安装 JDK 21、Maven、PostgreSQL 17 服务端工具及 psql，激活已安装项目依赖的 Python Worker 环境。以非 root 用户在仓库根目录执行。千人测试单独放在空闲资源上，避免与编译、推理和回归竞争。

如果需要覆盖全部资料交付测试，先在测试机启动 Python Worker，将 `FINFLOW_CREW_TEST_WORKER_PORT` 设为该 Worker 的本机端口并导出。省略端口会跳过四项依赖真实文件处理的测试。容量脚本的 Python 依赖见[复测步骤](teamops-capacity.md)。以下延迟上限是这台测试机的示例发布条件，部署时按业务要求事先设置。校验脚本会按 JAR 的 SHA-256 和副本数核对请求量、正确性与 P95。缺阶段、额外发送、非预期错误或超出预算均会导致非零退出。

```bash
set -euo pipefail
(cd backend-java && mvn -DskipTests package)
(cd frontend && node --experimental-strip-types --test tests/*.test.mjs && npm run build)
python scripts/verify-teamops-postgres.py --cluster
python scripts/verify-teamops-cluster.py
python scripts/verify-studio-scheduling-cluster.py
python scripts/verify-teamops-capacity.py --regression --counts-only --watch --mixed-rounds 3 --nodes 2 | tee results.jsonl
python scripts/check-teamops-capacity.py results.jsonl --watch --mixed-rounds 3 --nodes 2 \
  --jar backend-java/target/finbtp-backend-0.1.0-SNAPSHOT.jar \
  --inbox-p95-ms 1000 --managers-p95-ms 300 --write-p95-ms 3000
```

- 集群脚本启动两个独立 JVM，检查并发冷启动、跨节点会话、旧库升级、失败时释放初始化锁、真实 XLSX 转换及接管。调度脚本单独创建临时库与真实 Worker，先手动执行 SQL，再启用单次和周期调度。创建周期调度后强制停止保存计划的测试进程。检查存活节点输出的三个 CSV 汇总值依次为 30、100、200，调度历史只有两条。
- 队列项可以由其他实例领取。已经开始并且可能产生外部影响的执行失联后，保留已有成果和人工核对入口。迟到结果不能覆盖新的终态。人工继续之前核对模型费用、文件版本及外部操作回执。外部系统已受理的请求仍可能完成。
- 发现越权、重复交付、结果串用或错误汇总时，先停止相关执行与派单，隔离版本并留存审计证据。回退前停写和停旧队列，按一致时间点恢复应用、数据库、密钥和成果。外部工单、通知及计费单独核对。公司身份、设备和 WeTask 的真实联调按[内网验收清单](teamops-rollout.md)执行。
