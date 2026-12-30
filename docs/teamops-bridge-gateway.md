# 企业适配器专用 HTTPS 网关

[外部适配器](teamops-bridge.md)可从独立的 HTTPS 地址访问 Studio 的企业桥接接口。已有合规专用入口的部署可以沿用现有网关。没有专用入口时，在同一台 Docker 主机按需启用 [Compose 叠加文件](../docker-compose.bridge.yml)。更新产品不需要把企业域名、证书、令牌或上游实现复制到代码仓。

适用场景包括 WeTask MCP 适配器回传进度、Outlook 适配器同步日程和有企业授权的会议服务导入转写。WeLink 桌面 CLI 继续在员工电脑上运行，通过原工作台的 `/device/teamops/` 路由通信。浏览器、OAuth 登录回调和桌面客户端都不能使用这个网关。

如启用[员工个人 WeTask 通道](teamops-work-accounts.md)，保留路径 `/internal/teamops/personal/` 仅允许 GET `wetask/ready` 与 POST `wetask/account/claim`、`wetask/account/receipt`、`wetask/todos/claim`、`wetask/todos/receipt`。使用独立凭据。自建网关须先匹配上述路径，再拒绝其余个人请求，最后匹配普通组织规则。验证浏览器会话、组织令牌和个人通道写入均被拒绝。

## 部署

1. 先按[生产部署](teamops-production.md)配置 Java、数据库和存储，再按[企业连接策略](teamops-policy.md)配置租户和服务凭证。每个企业适配器只获得自己的租户和服务令牌。
2. 选择只用于适配器的 HTTPS 名称，例如 `bridge.internal.example`。同机的适配器进程应把该名称解析到 `127.0.0.1`。由企业 CA 签发带对应 SAN 的证书，准备 PEM 格式的完整证书链和匹配的私钥。私钥不得提交到 Git，由机密管理系统提供只读挂载，Nginx 主进程需要能在无人值守启动时读取。限制证书文件的宿主机权限。
3. 使用 [studio_site.py](../scripts/studio_site.py) 时，在仓库外的 `site.json` 的 `files` 对象中合并以下三个字段。路径相对站点目录，不要覆盖其他配置。自定义端口写在同一目录的 `site.env` 中，变量为 `STUDIO_BRIDGE_PORT`。网关只需证书链和私钥，Java 只需企业策略。

```json
{
  "connectors": "enterprise/connectors.json",
  "bridgeCert": "bridge/fullchain.pem",
  "bridgeKey": "bridge/server.key"
}
```

在仓库根目录运行 `python3 scripts/studio_site.py check --site "$STUDIO_SITE"`。检查通过后按升级计划使用 `deploy` 命令部署。站点工具自动加载叠加配置并检查证书链文件及私钥是否匹配，证书有效期、企业 CA 信任和域名须另外确认。

### 手工 Compose 环境

未使用站点工具时，可将以下变量加入仓库外受保护的 Compose 环境文件。证书路径和策略文件均使用 Docker 主机上的绝对路径。不要把三个挂载路径变量写入站点工具的 `site.env`。

```dotenv
FINFLOW_TEAMOPS_CONNECTORS_FILE=/etc/studio/enterprise/connectors.json
STUDIO_BRIDGE_TLS_CERT=/etc/studio/bridge/fullchain.pem
STUDIO_BRIDGE_TLS_KEY=/etc/studio/bridge/server.key
STUDIO_BRIDGE_PORT=9443
```

使用既有 Compose 项目名和完整叠加文件组合，保留部署中其他已启用的配置。以下命令展示基础组合，假设 `STUDIO_ENV` 已指向仓外环境文件。

```bash
studio_bridge_compose() {
  docker compose --env-file "$STUDIO_ENV" -f docker-compose.internal.yml \
    -f docker-compose.teamops.yml -f docker-compose.bridge.yml "$@"
}
studio_bridge_compose config --quiet
studio_bridge_compose up -d --wait teamops-bridge-gateway
studio_bridge_compose port teamops-bridge-gateway 9443
```

输出应为 `127.0.0.1:9443` 或自定义的本机端口。容器内始终监听 9443。网关通过 Docker 内部 DNS 解析 `java-api:8080`，同主机受控容器网络内使用 HTTP。不要公开 Java 端口。网关与 Java 共用专有部署网络，请勿接入不受信任的容器。容器内的 `127.0.0.1` 指容器自己。异机或容器化适配器需要由企业配置专用解析和受限 TLS 通道，检查证书名称和网络访问范围。不要把公共前端域名直接当作企业网关地址。

## 验收和维护

只在对应适配器进程中配置 `TEAMOPS_BRIDGE_URL=https://bridge.internal.example:9443` 及必要的 `TEAMOPS_BRIDGE_CA_FILE`，后者为适配器进程能够读取的内部 CA 信任文件。另按 SDK 约定注入租户、服务及其专用令牌。不得将私钥分发给适配器。执行以下只读检查。

```bash
PYTHONPATH=scripts python3 -B -m teamops_bridge status
```

- Compose 的 healthy 只表示 Nginx 进程已启动且配置校验通过。`status` 才会验证 HTTPS、证书、Java 路由和当前租户的凭证。两者均无法证明外部企业 API 业务执行成功。每一项操作还应在获准的测试项目中按真实上游结果核对。
- 网关拒绝携带 Cookie 或 Origin 的请求。只转发[固定路径及方法](../deploy/internal/bridge.conf)，保留列表分页和聊天接收公钥所需的查询参数。拒绝其他查询或路径，禁止写请求自动切换上游重试。正文上限为 1 MiB。请求日志已关闭，其他代理也不得记录认证头、工号、查询参数、正文或回执。
- 404 先核对专用域名、路由和方法。403 核对令牌、人员权限、服务范围及聊天授权。502 或 504 先查 Java 健康和内部 DNS。涉及发信、建单等已发出的动作先只读核对回执，不能直接重发。
- 轮换文件型证书后使用同一组合执行 `studio_bridge_compose up -d --wait --no-deps --force-recreate teamops-bridge-gateway`，再复测 SDK。轮换企业连接策略后须重新创建所有 Java 实例，避免不同实例持有不同授权。
- 停用前暂停所有桥接进程并核对在途操作。使用原组合执行 `studio_bridge_compose stop teamops-bridge-gateway`，再用 `studio_bridge_compose rm -f teamops-bridge-gateway` 仅移除该网关容器。最后从部署工具中关闭这项配置。单纯省略叠加文件可能留下仍在服务的旧容器。

## 隔离验证

在安装 Docker Compose v2、OpenSSL、Python 3.11+ 的独立测试机预备 `nginx:1.29-alpine` 和 `eclipse-temurin:21-jre-alpine`。构建 Java 包后从仓库根目录运行。

```bash
python3 -B scripts/verify-internal-gateway.py
```

该脚本使用本机 Docker Unix socket、一次性证书、随机凭证、独立 Compose 项目和 H2 数据库。测试临时发布仅供创建测试账号的 Java 回环端口，正式叠加文件不会发布这个端口。脚本验证 TLS 连接、路由、身份隔离、分页、日程、会议、派发和进度回传。验收数据及企业回执为测试输入，未连接外部公司系统。
