# 固定工序与通用助手的多实例运行

本文适用于固定工序 `fixed_work_run` 与通用助手 `assistant_run`。AI 成员协作使用独立的 [协作运行机制](crew-runtime.md)。定时工作流的触发以及图工作流的执行由各自的调度器负责。

## 实际使用

- 已排队的请求会保留在数据库中。只要有一个可用后端、有执行名额、原授权仍然有效，其他实例就可以取走它。刷新网页、切换实例无需重新提交。客户端重试同一次请求要沿用原请求编号。
- 等待确认的助手保留原任务。确认后会生成新的执行令牌，之前的工具回调失效。引导式网页工序在等待用户时让出执行名额，并继续保护同一会话和台账的顺序。服务恢复后只消费已经持久化的人工答复。
- 实例在模型推理、工具调用或外部写入中失联，未完成的执行会标为失败。业务负责人先查看已有成果和执行日志，再决定是否从已有检查点继续。工具可能已经向外部系统提交时必须先到目标系统核验。没有明确证据时不会自动重放。
- 用户中止后，已经提交的修改、已派发给其他系统的调用和已经发生的费用仍可能存在。外部系统能否取消、去重或回查取决于该系统的接口。在对接端保留业务请求编号和回执。不要把启动服务、主动中止或手动恢复解释为外部事务回滚。

## 部署和回退

首次升级前停发新请求，排空正在处理的旧任务并备份共享数据库与文件。停止所有旧版后端，再启动一个新版本完成 `team-fixed-runtime.sql` 初始化。核对在途记录和文件访问，再扩大副本数。旧版启动曾全量改写执行状态，不能与新版混跑。回退前同样先排空和停机，并按备份制度保留新列与历史记录。

各副本使用同一个 PostgreSQL 主库和同一文件存储，统一模型、密钥管理及限额配置。后端之间不需要共享进程内的任务队列。所有实例都要能访问已保存的输入版本和输出文件。扩容不会增加同一业务类型的并发上限。

每次执行在一个短事务中检查并发名额、认领队列项并写入随机令牌。启用 `finflow.limits.enabled` 后，`finflow.limits.concurrent-per-kind` 限制每种执行的总数，`finflow.limits.concurrent-per-user-per-kind` 限制个人在同一类型内的并发。共享工序按发起人计算。执行时间不占用配额行锁。

租约以数据库时间为准，有效期 90 秒，每个执行有独立的 15 秒心跳。到期的令牌不能续租、提交结果或发起新的网关写操作。正常关停只缩短本实例的租约，其他实例通常在 15 秒扫描周期内发现失联。硬停机后正常情况下约 105 秒内会看到中断。数据库中断或调度拥塞可延长清理时间。节点只是短时断连也可能被保守地判为中断。

事件序号在数据库中按会话分配，事务提交后通知本节点的网页。其他节点只在有订阅时检查缺失事件，默认间隔为 1500 毫秒，可用 `finflow.assistant.event-poll-ms` 调整。一个会话的多个标签页共用一次补读，按序推送。客户端断线重连应从上次确认的事件序号继续。

## 运维检查

以下查询不含账号、正文、网关令牌、工具参数和模型输入。长时间存在的过期执行需排查数据库连通性、调度线程和时钟，再核验外部回执。不要手工把运行中的记录改回排队。

```sql
select 'assistant' as kind, status, count(*) as total,
       count(case when lease_until <= current_timestamp then 1 end) as expired
from assistant_run where status in ('QUEUED','RUNNING') group by status
union all
select 'fixed', status, count(*),
       count(case when lease_until <= current_timestamp then 1 end)
from fixed_work_run where status in ('QUEUED','RUNNING','CANCEL_REQUESTED') group by status;
```

在 `backend-java` 运行 `mvn -Dtest=TeamFixedRuntimeTest,FixedWorkServiceTest,ContinuousAssistantFlowTest,OpenCodeWorkFlowTest,AgentWorkServiceTest,ExecutionCapacityTest test`。仓库根目录的 `python3 scripts/verify-teamops-postgres.py` 使用临时 PostgreSQL 验证并发场景。测试使用共享真实数据库的两个 Spring 执行器，控制模型响应到达的时刻。正式环境还应验证负载均衡、共享存储、真实断网、跨节点回调和外部提交结果核验。
