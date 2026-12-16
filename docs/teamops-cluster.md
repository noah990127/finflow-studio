# Studio 多实例启动与运维

适用于多个同版本 Java API 实例共用一套 PostgreSQL 数据库和一个 schema。H2 保留单机使用方式，不能让多个服务同时打开同一 H2 文件。下文的并发验收覆盖进程、数据库和表格转换，没有做真实公司容量压测或机房故障切换。

## 部署前检查

1. 采用数据库直连或支持会话绑定的连接代理。所有实例设置相同的 `DATABASE_URL`、`DATABASE_DRIVER=org.postgresql.Driver`、数据库账号及 schema。自定义 schema 请在 JDBC URL 设置 `currentSchema`。避免事务级或语句级代理，启动锁需要稳定的 PostgreSQL 会话。
2. 使用仓库默认的 Spring 启动脚本模式 `spring.sql.init.mode=always` 和非延迟初始化。应用角色需要建表、建索引和修改表结构的权限。隔离用户数据源，禁止数据连接访问应用主库凭据。
3. 每个正常实例使用自己的 JDBC 连接池。启动时每个实例额外使用一条独立短期连接。按「实例数 × 每实例池上限 + 并行启动实例数 + 监控与维护余量」规划 PostgreSQL 连接数。用 `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` 控制池上限，先压测再扩容。不要让每个实例都耗尽单库的连接预算。
4. 所有实例共享会话签名密钥、身份配置、企业映射、自动化策略和受控对象存储。内网 Compose 使用 S3 服务。不同主机的本地目录不会自动同步。给每个实例独立的本地缓存和临时目录。配置要点见 [统一登录](teamops-sso.md)。
5. 先备份数据库和对象存储，在隔离副本完成迁移与恢复演练。首次升级应暂停新增任务，排空旧实例的执行，核对已向外发送的操作，再关闭旧实例。旧版转换记录没有租约，若旧进程仍在执行，新进程无法判断其是否已退出。

## 启动与上线

Java 的 `PostgresStartupGuard` 在 Spring SQL 脚本运行前获取 PostgreSQL 会话级 advisory lock。锁由固定命名空间和当前 schema 的哈希确定。它覆盖建表、增量 DDL、首个管理员、企业账号核对、内置模板和其他单例初始化。全部单例创建后显式解锁并关闭专用连接，初始化失败时也会关闭连接。数据库会在会话断开后自动释放锁。H2 不执行 PostgreSQL 语句。

首次启动建议先放行一台实例，检查 `/actuator/health` 为 `UP`，核对账号、模板和待处理任务，再分批增加副本。每个实例都会重新运行幂等脚本。获取启动锁超时为 120 秒，失败实例不应接收流量。大量同时重启会使后面的实例排队。启动探针需留出迁移和排队时间，实例启动失败时采用退避重试。

本次移除了 `schema.sql` 中原本每次启动都执行的三条删表语句。旧实验表 `shared_workspace`、`shared_workspace_member`、`shared_work_run` 可能仍有未归档记录。现行应用不再读取它们，新库也不会创建。保留旧表以供管理员核对、归档和按数据保留政策处理。曾被旧版本删除的数据只能从备份中恢复。回滚旧应用前还要检查旧包是否包含这些删表语句。

## 调度与恢复

- 常规扫描使用四个 `studio-scan-` 工作线程，指定 `leaseScheduler` 的工作流及表格续租使用另外两个 `studio-renew-` 线程。网络、模型调用和长扫描不能放在续租线程上。线程隔离仍需数据库连接、CPU 和可用的数据库。
- 表格任务以数据库时间记录 90 秒租约，每 15 秒仅续期当前实例正在执行、尚未过期的尝试。每 10 秒扫描队列和到期任务。空租约的旧运行记录也参与恢复。单实例实际转换量受 `finflow.spreadsheet.max-concurrent-conversions` 限制，默认 2，最大 8。转换、读写文件期间不占用长事务。
- 每次尝试有独立输出路径。只有当前版本且持有有效租约的尝试才能在一个事务中替换分片清单和完成状态。过期尝试即使返回也无法覆盖接管者结果。机器终止、网络故障或对象存储删除失败可能留下未引用文件。清理前同时核对当前分片、在途尝试、备份和保留期，切勿直接按目录日期删除。
- 进程崩溃后同一输入可能被重新计算。外部系统操作、消息发送和计费调用仍需相应的幂等键、回执核对和独立授权。部分成功时先查证外部结果，避免盲目重发。

## 值班检查

以下只读查询用于检查启动等待和转换积压。普通运行期间通常没有启动锁。若长期存在，检查持锁进程和 PostgreSQL 日志，确认 DDL 是否等待其他事务。暂停继续扩容，避免绕开启动锁或直接更新任务状态。

```sql
select l.pid, l.granted, a.state, a.wait_event_type, a.wait_event, a.backend_start
from pg_locks l join pg_stat_activity a on a.pid=l.pid
where l.locktype='advisory' and l.classid=198718021
  and a.datname=current_database();

select status, count(*) as jobs, min(updated_at) as oldest_update,
       count(*) filter (where status='RUNNING' and
         (lease_until is null or lease_until<=current_timestamp)) as expired
from spreadsheet_conversion_job group by status;
```

关注健康探针、连接池等待、数据库锁等待、调度线程延迟和到期任务趋势。发现异常先查看节点日志并核对实际文件，再决定是否停止故障实例。停机回滚前冻结写入并核对备份时间点。启动串行化不提供整批迁移事务或跨版本双写兼容性。

## 可重复验收

使用 JDK 21、Maven、Python 3.11+ 和 PostgreSQL 的 `initdb`、`pg_ctl`、`psql`，确保它们在 PATH 中。以非 root 用户运行。

```sh
(cd backend-java && mvn -Dtest=SpreadsheetLeaseTest,SpreadsheetCsvConverterTest,AccountLifecycleTest package)
python3 scripts/verify-teamops-cluster.py
```

脚本也支持 `--jar` 与 `--java`。它使用临时目录、随机端口和临时凭据，在回环地址启动隔离 PostgreSQL 和两台真实 JVM。先从外部持有同一启动锁，确认两台均在建表之前等待。放开后验证引导数据唯一、跨实例登录会话，以及并发请求只生成一次实际 XLSX 转换结果。再保留旧表样本，构造缺少租约列的旧库及中断任务，验证错误的统一登录配置触发启动失败并释放锁，最后并发重启并确认历史记录仍在、任务只被接管一次。脚本退出时关闭测试进程并清理测试目录。
