# TeamOps 企业连接的授权与人员映射

部署时可把该文件登记在[独立站点](teamops-site.md)的 `files.connectors`。适配进程经[专用 HTTPS 入口](teamops-bridge-gateway.md)访问，网页和桌面端继续使用原地址。

未设置 `FINFLOW_TEAMOPS_CONNECTORS` 时，Java 后端关闭全部企业连接。该环境变量对应 `finflow.teamops.connectors`，值为服务进程可读的 **JSON 文件路径**。文件只在启动时读取。建议将它作为只读 Secret 挂载到 Java 容器，例如 `/run/secrets/teamops-connectors.json`。仅授予该服务账号读取权限，禁止放入仓库、前端、模型上下文或日志。

## 试点配置

先由企业管理员核对本地租户、账号、项目和企业员工 ID，逐项批准可收取纪要的企业邮箱。下例为结构示意，占位符不能用于启动。只开通所需的服务，其余令牌字段直接省略。

```json
{
  "tenants": {
    "<本地租户ID>": {
      "welinkToken": "<独立生成的WeLink连接令牌>",
      "outlookToken": "<独立生成的Outlook连接令牌>",
      "wetaskToken": "<独立生成的WeTask连接令牌>",
      "people": {
        "alice": {"employeeId": "E-1001", "email": "alice@corp.example"},
        "bob": {"employeeId": "E-1002", "email": "bob@corp.example"}
      },
      "projects": {
        "<本地项目ID>": "OPS-1"
      },
      "wetaskProjects": {
        "P01": "交付试点",
        "P02": "运营改进"
      }
    }
  }
}
```

- 每个租户的每项服务使用独立的随机 Bearer 令牌。由密钥管理系统使用至少 32 个随机字节生成，建议编码为 64 位十六进制字符串。配置只填令牌值，内部请求使用 `Authorization: Bearer <token>`。服务检查 RFC 6750 字符集、长度（含末尾填充最多 512 个 ASCII 字符，去除填充至少 32 个）和全局唯一性。随机性由生成方保证。
- 仅向对应租户、对应服务的内网适配器分发其专用令牌。企业 OAuth 凭据、邮箱密码、WeTask MCP 密钥等只在获准的适配器侧管理。内部接口限制在受信网络，使用 TLS，禁止反向代理记录认证头或请求正文。
- 私聊片段转交默认关闭。企业批准后，可在对应租户设置 `"chatEnabled": true`，并配置 `welinkToken` 和人员映射。机器人可接触用户主动分享的明文，接入前请核对[分享范围与加密流程](teamops-bridge.md#可选的-welink-私聊片段转交)。
- 本地租户 ID、账号名和本地项目 ID 最长 64 个字符，员工 ID 和外部项目键最长 256 个字符。均使用非空字符串，精确匹配，禁止空白和控制字符。每个映射账号必须有员工 ID。同一租户内员工 ID 和外部项目键分别唯一。
- 开通 Outlook 时，每个映射账号都需填写单个企业邮箱。仅支持不含显示名的普通 ASCII 地址，忽略大小写检查重复。未开通 Outlook 时可以省略邮箱。系统检查格式和明确列出的地址，企业域名归属、别名和转发规则由管理员核验。不会根据登录名拼接地址，也不会使用会议原文中的地址。
- 目录映射只负责身份对应。业务操作仍需核验在职账号、租户、成员和项目权限。禁止依靠同名、显示名或任意请求字段补全未知身份。

## 授权 WeTask 项目

- `wetaskWorkspace` 为可选布尔值。启用后，已接入项目中的新正式派单自动创建 WeTask 工单，个人工作台开始查询各项目中本人的未结工作。请先完成[自动建单与待办适配](teamops-wetask-automation.md)。已开启的站点升级前也需核对外发权限。
- `wetaskTaskBaseUrl` 仅在上述模式下可选，用于为个人待办生成详情链接。使用管理员核准的 HTTPS 路径前缀，不能含用户信息、查询串、片段或相对路径段。缺省时仅展示可复制的工单编号。

开通 `wetaskToken` 后，管理员可按租户采用以下两种方式。两项都可省略，系统不会按项目名称推断目标。

- `projects` 将本地项目 ID 固定映射到 WeTask 项目键。旧配置继续生效，项目页只读。
- `wetaskProjects` 将可选的 WeTask 项目键映射到展示名称。名称最长 160 个字符，禁止空白名称和控制字符。只列出允许本租户项目管理人员选择的目标。此清单由管理员维护，工作台不会向 WeTask 拉取全量目录。

同一租户内，`wetaskProjects` 的键与 `projects` 的值不能重复，否则服务拒绝启动。每个目标同一时间只能绑定一个本地项目。项目负责人或其他有该项目管理权限的用户可在[项目连接](teamops-project-connections.md)选择目标。选择后即可用于任务发布和[关联已有任务](teamops-progress.md)，无需重启。

修改授权清单须重启所有 Java 实例。移除已绑定的键后，系统保留历史关联，停止向该目标发起新派单和同步进度。请先核对未完成任务及派单回执，再调整授权。

## 可选的内网 Docker Compose 部署

使用 Compose v2，从仓库根目录操作。先按[内部部署指南](内部部署与项目管理数据.md)准备 `deploy/internal/.env`、镜像和数据备份。在 `docker-compose.internal.yml` 后追加 `docker-compose.teamops.yml`，不要同时加载开发用的 `docker-compose.yml`。只使用内网基础配置时，企业连接保持关闭。

把上述 JSON 放在宿主机仓库和构建目录之外。宿主机变量 `FINFLOW_TEAMOPS_CONNECTORS_FILE` 仅填写绝对路径。Compose 只向 `java-api` 授予这个文件型 Secret，并把容器变量 `FINFLOW_TEAMOPS_CONNECTORS` 指向只读挂载的 `/run/secrets/teamops-connectors.json`。本地 Compose 通过绑定挂载提供文件，宿主机负责加密存储和权限控制。当前 Java 镜像以 UID 10001 运行，建议将文件限定为对应用户可读、权限 `0400`。启用用户命名空间或 rootless Docker 时按实际 UID 映射设置。

替换示例路径。常规部署使用下列命令。若首次部署尚未构建镜像，可在校验 Compose 配置后先运行 `teamops_compose build`。

```sh
export FINFLOW_TEAMOPS_CONNECTORS_FILE=/etc/finflow/teamops-connectors.json
teamops_compose() {
  docker compose --env-file deploy/internal/.env \
    -f docker-compose.internal.yml -f docker-compose.teamops.yml "$@"
}

test -f "$FINFLOW_TEAMOPS_CONNECTORS_FILE" &&
  teamops_compose config --quiet &&
  teamops_compose run --rm --no-deps --entrypoint sh java-api -ec \
    'test -s "$FINFLOW_TEAMOPS_CONNECTORS" && test -r "$FINFLOW_TEAMOPS_CONNECTORS" && test ! -w "$FINFLOW_TEAMOPS_CONNECTORS"' &&
  teamops_compose up -d &&
  teamops_compose ps
```

`config --quiet` 只校验配置合并，避免打印展开后的基础服务密钥。临时容器检查文件非空、可读且不可写，不输出内容。启动时由 Java 校验策略。等待 `java-api` 变为 healthy 后再接通适配器。

**内网 TLS 入口由部署方提供。** 叠加配置不发布 Java 端口，也不修改前端 Nginx。浏览器使用原有工作台域名和 `/api/`，请在公共网关明确拒绝 `/internal/`。在受信网络部署独立的 HTTPS 网关，仅允许获准的适配器网段访问所需的 `/internal/teamops/{tenant}/{provider}/` 路径。网关在受控的同机 Compose 网络内可将原路径及 `Authorization` 原样转发给 `http://java-api:8080`。跨主机链路也要使用 TLS。不要对外发布 8080，不记录授权头、查询参数、请求或响应正文。

在适配器主机按[内网 Agent 说明](teamops-bridge.md#部署与连通性)注入单租户、单服务的连接变量。`TEAMOPS_BRIDGE_URL` 指向独立网关的 HTTPS 源地址，使用内部 CA 时配置 `TEAMOPS_BRIDGE_CA_FILE`。运行 `PYTHONPATH=scripts python3 -B -m teamops_bridge status`，确认身份验证和证书校验通过。该命令不领取或发送任务。

## 变更与故障排查

变更前暂停相关适配器，检查待处理的发送和建单记录。更新 Secret 后重启所有 Java 实例，并为对应适配器同步新令牌。撤权时删除该服务令牌或对应映射，同时撤销企业侧不再需要的授权。未重启实例仍持有旧策略。已经外发的内容无法通过撤销令牌召回。

使用上述叠加配置时，替换文件并复核权限后运行 `teamops_compose up -d --no-deps --force-recreate java-api`，确保重新挂载新文件。要整体停用，先暂停适配器并关闭独立网关入口，再运行 `docker compose --env-file deploy/internal/.env -f docker-compose.internal.yml up -d --no-deps --force-recreate java-api`，移除容器的 Secret 挂载及路径变量。

配置文件不可读、字段名错误、JSON 键重复、令牌复用、人员或项目映射歧义时，服务拒绝启动。启动异常隐藏原始解析消息和路径，运维应在安全环境逐项检查文件，避免将配置粘贴到工单或在线校验工具。认证失败及未获授权的映射均返回统一拒绝信息。

## 本地验收

使用 JDK 21、Maven 和 Python 3.11 以上版本，从仓库根目录运行以下命令。

```sh
(cd backend-java && mvn -Dtest=EnterprisePolicyTest,EnterpriseProgressTest package)
python3 -B scripts/verify-teamops-enterprise.py
```

Java 测试覆盖令牌隔离、未知身份、地址和配置校验、并发绑定、手工关联及进度回传。脚本使用临时 H2 数据库与随机端口，先在连接关闭的状态下创建测试账号和项目，再注入临时策略并重启。它通过本机 HTTP 请求检查日程、私有纪要、人工确认和领取、回执去重、主持人授权派单、个人与管理视图的进度及独立验收。退出时清理进程和临时数据。

测试事件与回执由脚本提供，不能证明企业服务已接收邮件或创建任务。外部接口、授权范围和联调条件见[企业接入核对](teamops-enterprise.md)。
