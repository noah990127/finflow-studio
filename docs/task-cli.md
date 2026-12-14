# 从 Studio 接入企业任务 CLI

目标是让项目工序通过已有连接读取任务，并让有权限的人确认一次更新。默认关闭。仓库不包含企业 CLI、凭据或企业任务数据。下文的 `read`、`list` 和 `update` 是 Studio 的协议动作。请根据内网实际安装的 wetask-cli 版本实现转换，不能把协议动作当作真实子命令。

## 接入范围

- [TaskCliConnector.java](../backend-java/src/main/java/com/finflow/studio/business/TaskCliConnector.java) 负责启动固定程序、传递 JSON 和校验回复。只允许服务端配置的项目、目标空间和写字段。
- [BusinessConnections.java](../backend-java/src/main/java/com/finflow/studio/business/BusinessConnections.java) 复用项目权限、操作记录、版本检查与写后回读。原有 HTTP 连接继续可用。
- 工作流可以通过 `external.read` 读单条，通过 `source.pull` 把分页资料存进已建的项目资料系列，通过 `external.verify` 核验历史操作。先读取项目连接目录，使用返回的连接 key，不能用别名猜测 key。
- 个人周会工作流的 `object.merge_file` 仍然只更新项目内台账。连接的存在不代表同意同步。团队工作台的派发、验收和权限继续由 TeamOps 管理。
- 更新入口是项目的连接 API。当前组件规划器仍排除 `external.update`，没有自动将周报中的变更写回企业系统。需要自动写回时，先做逐项差异预览和授权，绑定本轮目标 ID、版本、变更及操作编号，复用现有操作记录。没有提供任意命令、创建或删除入口。

## 部署时先只读

1. 在内网实现独立可执行适配器。建议放在内网仓库的 `integrations/wetask/`。Java 21 服务会直接执行这个程序。把适配器、真实 CLI 和必要运行时装进内部 java-api 镜像，或只读挂载到容器。基础镜像不保证有 Python 或 Node。容器内服务账号 UID 为 10001，需要有执行权限。
2. 复制[示例配置](../deploy/internal/task-cli.example.json)到仓库外的受控目录。用 Studio 个人项目 ID 替换 projects 下的示例键，用真实任务空间 ID 填写 workspaceId。每个项目可配置一个任务目标。alias 以小写字母开头，仅允许小写字母、数字和短横线，最长 63 字符。writeFields 初始为空。不要为不同空间复用同一别名，否则历史操作可能指向错误空间。
3. 在 Java 进程设置 `FINFLOW_TASK_CLI_CONFIG` 为配置文件的绝对路径。使用 `docker-compose.internal.yml` 时可添加以下内部覆盖文件。示例路径都需要替换，目录和文件由管理员维护，Studio 用户不能写入。凭据按企业要求单独挂载，服务端和适配器都不要记录密钥。

```yaml
services:
  java-api:
    environment:
      FINFLOW_TASK_CLI_CONFIG: /etc/studio/task-cli.json
    volumes:
      - /srv/studio/private/task-cli.json:/etc/studio/task-cli.json:ro
      - /srv/studio/wetask:/opt/studio/wetask:ro
```

4. 重启 java-api。在「连接管理 → 添加连接」填写名称、`task-cli://wetask`，可写字段留空。任务地址不接收用户令牌。只有服务端和项目连接都允许的字段才能写入。首次启用写入时，先在沙箱配置服务端字段，再创建一个限定字段的新连接。原只读连接可保留。
5. 先用已知任务 ID 和分页结果对照真实任务空间。出问题时在连接管理停用该连接。全局停用可移除环境变量并重启，历史操作记录保留。停用不会撤销已经发出的操作。

## 适配器协议 studio-task-v1

一次请求启动一次进程，不传命令行参数。读标准输入直到 EOF，按 UTF-8 解析一个 JSON 对象。标准输出只写一个 JSON 回复，进程退出码为 0。禁止输出日志、彩色提示、凭据和无关字段。Java 丢弃 stderr，输入输出各限 1 MiB，每个 Java 实例最多 4 个并发进程，单次调用限 30 秒。适配器应给子进程设置更短超时并回收子进程。非零退出、超时、错误空间或无效回复一律无法确认结果。

子进程环境只含 PATH=/usr/bin:/bin 和 LANG=C.UTF-8。适配器使用可信绝对路径和参数数组调用 wetask-cli，禁止 shell 拼接。凭据由内网适配器根据授权映射从受控凭据文件或密钥服务获取。actorId 是 Studio 身份上下文，适配器仍须核对用户、项目和任务空间权限。不能让通用高权限账号替所有人操作。输出会作为业务内容保存，限制字段并清理敏感内容。

请求示例

```json
{"protocol":"studio-task-v1","projectId":"studio-project-id","actorId":"studio-user-id","workspaceId":"workspace-01","action":"read","payload":{"recordId":"XM-01"}}
```

回复示例

```json
{"protocol":"studio-task-v1","workspaceId":"workspace-01","code":200,"body":{"id":"XM-01","revision":"17","values":{"status":"进行中","hours":12}}}
```

| action | payload | 成功时的 body |
| --- | --- | --- |
| read | `{"recordId":"XM-01"}` | id 必须完全匹配，revision 使用真实的非空版本字符串，values 只返回必要字段 |
| list | `{"cursor":"","limit":100}` | `{"items":[{"itemKey":"XM-01","revision":"17","ready":true,"title":"验收","content":"状态为进行中","sourceUrl":"","happenedAt":"2026-12-14T01:00:00Z"}],"nextCursor":"next"}` |
| update | `{"recordId":"XM-01","expectedRevision":"17","operationKey":"approval-001","changes":{"status":"已完成"}}` | `{}`，随后 Studio 再调用 read 按变更字段逐项核对 |

分页每页最多 100 条，按来源身份与版本去重。未就绪条目带 ready=false，当前游标暂不推进。nextCursor 要能安全续读。返回的 workspaceId 必须来自已验证的真实目标。任务编号须使用稳定 ID，不能靠标题或人名猜测。

- 读成功用 200，写成功用 2xx。版本冲突用 409 或 412。明确拒绝用 400、401、403、404 或 422。其他异常按结果未知处理。真实 CLI 不支持有条件更新或可靠的防重机制时，保持只读。
- `POST /api/projects/{project}/business/connections/{key}/updates` 请求体就是 update 的 payload。通过已登录的 Studio 项目身份调用。请求前应展示旧值和新值并获得授权。每笔业务变更分配稳定的 operationKey，不能为超时重试换号。适配器按空间、项目、操作号隔离幂等记录，并在真实系统原子检查版本。
- `GET /api/projects/{project}/business/connections/{key}/operations` 查看记录。`POST /api/projects/{project}/business/connections/{key}/operations/{id}/verify` 只读核验。id 是返回的操作记录 ID。VERIFIED 表示读回的字段匹配。UNKNOWN 不代表未写入，不得补发。
- 同一任务的重复办理要使用同一连接。若 CLI 有更新延迟，先查操作历史再只读核验。任务状态枚举、工时单位、时区、负责人账号映射都需要内部验证。

## 内部 AI 接手说明

请先阅读本文件与 [TaskCliConnectorTest.java](../backend-java/src/test/java/com/finflow/studio/business/TaskCliConnectorTest.java)。检查内网安装的 wetask-cli 的版本、帮助和只读样例，整理实际命令、身份授权、分页、任务字段和版本能力。实现独立的 studio-task-v1 适配器，先验证查询和分页，不要修改 Studio 的项目权限或开启任意命令。用脱敏样本补契约测试，测试错误空间、无权限、超时、字段冲突和丢回执。未确认写权限及真实 CLI 的条件更新和幂等能力前只开放读取。获得授权后仅在沙箱验证一次更新、重复请求不重复修改、版本冲突不覆盖、丢回执只核验。不要操作生产任务。交付代码、部署覆盖文件示例、实际测试结果和回滚方法。

Java 回归可在 backend-java 下执行 `mvn -Dtest=TaskCliConnectorTest,BusinessConnectionsTest test`。仓库里的模拟程序只验证协议与防重行为，不证明企业 CLI 已联通。
