# Studio 内网站点与产品升级

每次升级请从[内网任务书](teamops-workbench-agent.md)进入。原生 `deploy` 会在原站点下自动登记部署、生成[本次验收清单](teamops-acceptance.md)，不会自动判定业务通过。

**已经在内网接过 WeLink 或 WeTask 的团队**，首次切换请先把[这份执行任务](teamops-site-agent.md)交给内网 Agent。保留已有部署和所有本地改动，在独立目录迁出企业代码，再用两个获准账号做对照验收。工具不会自动识别并搬运未知的私有实现。


个人 WeTask 连接沿用站点的 `connectors` 文件。在现有 `tenants` 同级加入 [`personalWeTask`](teamops-work-accounts.md)。仅启用个人通道时保留空的 `tenants` 对象。不要把 `personal` 当成组织。部署检查会拒绝复用服务密钥、引用未知组织、重复工号或把写入配置加入个人通道。

## 哪些东西跟着产品升级

| 位置 | 负责的内容 | 更新产品时 |
| --- | --- | --- |
| 产品工作树，例如 `/srv/releases/<sha>` | 网页、身份验证、权限、任务与进度、设备队列、审计、桥接协议、迁移脚本 | 用已核准的提交新建工作树，保持版本受控文件不变 |
| 站点，例如 `/srv/studio-site` | 私有环境、身份名册、连接策略、信任库、密钥、分发包、站点锁 | 复用同一路径。只读挂载到对应服务 |
| 内网适配工程和独立运行环境 | 企业登录网关、授权页、目录导出、WeTask MCP、日历及通知、可选的企业会议源、模型协议转换 | 独立构建和回退。只在协议或业务有变化时升级 |
| 运行数据 | 数据库、对象存储、应用加密密钥、适配器游标、外发幂等记录、在途回执 | 使用原数据卷与持久库。按同一时间点备份并演练恢复 |
| 员工电脑 | 本机助手、WeLink CLI、本人登录态、设备密钥和企业原生适配程序 | 保留原配置和授权。凭据不会被上传到服务器 |

站点必须位于所有 Git 工作树、镜像构建上下文和 Web 根目录之外。适配源码由内网独立保管。SDK、签名制品与配置分开发布，禁止把企业令牌、工号、真实地址、会议内容和私有二进制提交给产品仓。生产镜像使用不可变标签，保留上一套制品。兼容范围以当前发布的协议及实测结果为准。

## 首次建立站点

部署工具面向 Linux、Python 3.11+、Docker Compose v2 和仓内 `docker-compose.internal.yml`。使用同一受控主机上的 Docker Unix 套接字。`status`、`check --live` 和 `deploy` 拒绝远程 Docker 目标。命令隔离调用者的同名环境变量，需将原有配置显式落入站点。已有 K8s、外置数据库、定制镜像或额外卷时，保留原编排，逐项对照[挂载映射](../scripts/studio_site.py)和各接入文档生成内网自己的 Secret 和工作负载清单。不要用基础 Compose 接管自定义拓扑。

从已审查的新工作树执行。`STUDIO_SITE` 必须指向尚不存在的目录。先从原服务的 Compose 标签核对项目名，以及项目名对应的卷和网络。原配置若分散在多个文件或注入系统，先在受保护环境整理一份等效文件。不要输出展开后的配置。

```sh
umask 077
export STUDIO_SITE=/srv/studio-site
python3 scripts/studio_site.py contracts
python3 scripts/studio_site.py init --site "$STUDIO_SITE" --project "$OLD_PROJECT" --from-env "$OLD_ENV"
```

`--from-env` 逐字节复制一个文件，不改原文件。**仅全新独立安装**可以改用 `--new`，此选项生成独立的引导凭据。不要对已有数据库、对象库或账号体系重新生成密钥。站点建议 0700，`site.env` 0600，目录必须由受信任的部署账号控制。生产管理员应安全备份站点并限制改写权限。

1. 在站点的 `site.env` 中保留原密码、密钥、外部源站、端口、镜像版本、模型选择和容量设置。沿用 Compose 的 dotenv 引号和转义，一行一个大写变量，避免重复或依赖交互式 shell。不要写 `COMPOSE_*`、`DOCKER_*`、带凭据的构建源或令牌形式的构建参数。旧版省略的必要变量参考 [env.example](../deploy/internal/env.example) 补齐。不得将占位值带入生产。
2. 由授权人员或密钥管理系统在站点内提供需要的文件。将以前的 `FINFLOW_AUTH_SSO_FILE`、`FINFLOW_TEAMOPS_CONNECTORS_FILE`、`FINFLOW_TASK_CLI_CONFIG` 等宿主路径改为 `site.json` 的 `files` 项，从站点环境副本移除原路径。工具自动组合基础 Compose 和相应挂载，使用它时不要再叠加老的 SSO、TeamOps 或设备 Compose 命令。
3. 先核对下面的最小示例，在 `site.json` 中沿用原项目名，仅加入已经配置的项目。路径相对站点目录。`requires` 列出内网依赖的协议，未知版本直接拒绝。每个服务只接收自身的文件。Java、Worker 镜像默认 UID 10001，使用文件所有权、ACL 或受控组赋予对应读取权，目录需要遍历权。签名密钥和厂商上游登录态不放入产品容器。

```json
{
  "version": 1,
  "project": "finflow-internal",
  "requires": ["studio-site/v1", "teamops-bridge/v1", "company-portals/v1"],
  "files": {
    "connectors": "policy/teamops.json",
    "portals": "navigation/portals.json",
    "bridgeCert": "tls/bridge.crt",
    "bridgeKey": "tls/bridge.key"
  }
}
```

### 按需配置的接口

| `files` 字段 | 本次部署的作用与约束 |
| --- | --- |
| `oidc`、可选 `identities` | [统一登录与身份名册](teamops-sso.md)。支持原单文件。独立名册使用 `oidc-identities/v1`，必须与登录配置的 issuer 和 clientId 相同，移出内嵌名单。遗漏用户会触发撤权，迁移前逐人比对 |
| `connectors` | [租户、服务、员工和项目授权](teamops-policy.md)。上游授权与 Studio 桥接令牌分离。内网进程独立安装 [teamops-bridge/v1](teamops-bridge.md)，按服务和租户分配凭据 |
| `bridgeCert`、`bridgeKey` | [私有 HTTPS 网关](teamops-bridge-gateway.md)，两项同时提供并要求 connectors。默认仅宿主回环 `127.0.0.1:9443`，端口可由 `STUDIO_BRIDGE_PORT` 更改。已有受控入口可省略两项。普通网页入口拒绝 `/internal/`，旧适配器需先迁移到专用地址 |
| `portals` | `company-portals/v1` 固定企业入口，见下文。面向整个部署，按用户和租户的授权由企业服务校验 |
| `mail` | [internal-https/v1](teamops-notifications.md) 通知网关，开启后锁定内网通道。Outlook 的会议纪要审批外发仍走企业桥接。原 Resend 部署可继续沿用原编排 |
| `javaTrust`、`workerCa` | Java 只读 JKS 信任库与 Worker PEM 信任包。用包含全部获准根证书的独立文件，无客户端私钥。两者会替换对应默认信任来源。浏览器、桌面和桥接进程分别配置其信任链 |
| `openaiKey`、`deepseekKey` | [模型网关](teamops-model-configuration.md) 的 Worker 文件密钥。显式设置批准的 HTTPS 地址、模型、提供方以及各功能允许的基址。旧明文与文件不能并存，浏览器 Agent 的授权单独管理 |
| `devicePackages` | [Windows 企业发行](enterprise-desktop-release.md) 设为 `desktop/current.json`，清单摘要随受保护指针传入。旧的固定目录模式仍支持 EXE、ZIP 和 SHA256SUMS，使用该模式才在 site.env 指定 `FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256`。已有桌面管理系统时可省略 |
| `taskCli`、`taskProgram` | 仅限已审查的[个人项目任务 CLI](task-cli.md) `studio-task-v1`。两项成对配置，配置中 `executable` 固定为 `/opt/studio/task-adapter`，程序须能在 Java 容器内执行。这会授予服务端执行能力。默认关闭，禁止在此放置 WeLink CLI，不用于团队 WeTask MCP |

企业账号绑定页面可由内网服务独立托管。以下是 `portals` 文件结构，删除未提供的服务。使用不含用户信息、查询和片段的固定 HTTPS 地址。账号与隐私页面只展示入口和域名，链接不传工作台令牌。企业页面须自行验证用户、租户、授权及撤销，模型不能设置这些链接。若现有私有页面依赖内部 API，请先迁移到内网适配工程并重新验证权限。

```json
{
  "version": 1,
  "links": {
    "wetask": "https://tasks.company.example/connect",
    "outlook": "https://mail.company.example/permissions",
    "welinkHelp": "https://help.company.example/desktop"
  }
}
```

## 预检、冻结接入范围、部署

```sh
python3 scripts/studio_site.py check --live --site "$STUDIO_SITE"
python3 scripts/studio_site.py pin --site "$STUDIO_SITE"
```

`check` 检查协议、部分文件结构、证书与私钥匹配、桌面制品摘要、模型基址、必要变量及实际 Compose 渲染的只读挂载，不访问企业业务接口。`check --live` 还会检查本地部署。原项目必须具有归属正确的 `postgres-data`、`objects`、`api-data` 卷。旧 Java 容器仍有的企业挂载不可直接省略，计划下线应先按对应服务撤权流程处理。站点默认注入 `FINFLOW_AUTH_SSO_GUARD=true`，防止漏配 SSO 批量停用原用户。它无法识别部分名单遗漏，仍需审查人员增减。

全新站点有 `site.fresh` 标记，仅可用于没有原容器及数据卷的项目。首次部署成功后自动移除。若首次启动中途失败且已创建了卷，先核实项目、卷归属、数据库状态和恢复方案，确认能按已有站点接管后将标记移入受保护的备份目录，重新运行 `check --live`。不要补造标记强行创建新库。

`deploy` 要求先锁定。`pin` 在站点内原子写入 `site.lock.json`，只保存项目名、所需协议和挂载项名称。锁存在时增加或移除接入项、改项目名或协议会阻止检查及部署。业务有意改变时，先审查差异并备份旧配置，然后执行 `pin --replace --site "$STUDIO_SITE"`。日常轮换密钥与名册无需重新锁定。锁不保护文件内容、实际账户权限或数据卷，需通过独立审批和备份管理。升级时确认原锁仍在，勿删除或自动重建它来绕过检查。

切换前完成[部署和数据回退演练](teamops-production.md)及[回归清单](teamops-rollout.md)。在隔离环境验证 UID 实际读取、服务启动、证书有效期、私网解析、授权、接口和业务。需要停机窗口时，先暂停入口、派发和定时作业，排空在途工作，核实未决回执并停止旧写实例。切勿让新旧版本同时处理同一数据库和外部队列。

```sh
python3 scripts/studio_site.py deploy --site "$STUDIO_SITE"
python3 scripts/studio_site.py status --site "$STUDIO_SITE"
```

`deploy` 实际执行 `docker compose up -d --build --wait`，可能重建服务和迁移数据库。它不会备份、主动清理旧容器或回滚。替换挂载文件后应再次部署，使相关服务读取新文件。检查服务状态并执行双账号验收后再恢复流量和定时作业。若失败，暂停新增写入，按已核准的数据库兼容性和恢复方案切回旧制品、旧站点及匹配的持久数据，核对外部副作用。不要仅切回 Git，不执行 `down -v`。

## 以后升级

在已有此工具的产品工作树中操作。`REMOTE` 是批准的上游或内网镜像，`SHA` 是本次经核实的完整小写提交号，`NEXT` 是全新的同级目录。

```sh
set -eu
git fetch "$REMOTE" refs/heads/codex/teamops
test "$(git rev-parse FETCH_HEAD)" = "$SHA"
python3 scripts/studio_site.py stage --site "$STUDIO_SITE" --revision "$SHA" --destination "$NEXT"
cd "$NEXT"
test "$(git rev-parse HEAD)" = "$SHA"
test -f "$STUDIO_SITE/site.lock.json"
python3 scripts/studio_site.py contracts
python3 scripts/studio_site.py check --live --site "$STUDIO_SITE"
git status --porcelain
```

`stage` 仅从已取回的提交创建独立工作树，保留原文件、未提交修改和原站点。新版本代码应在读取私有站点前审查。随后对照已装 SDK 的 `contract` 和只读 `status`、本机 `check-cli`、运行中的 API、测试账号与上游授权做兼容回归。通过后按上节切换。发现缺失能力时保留当前版本并记录接口差异，通用扩展由产品仓补齐，无需每次把内网代码合并回产品。
