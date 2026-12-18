# 纯 Web 浏览器执行与实时接管

> 企业站点现在默认使用[员工本机浏览器](browser-desktop.md)。下文只介绍保留的服务端浏览器配置。不要用这些旧配置排查本机模式或启用自动回退。

## 架构与扩展点

用户不安装任何客户端。Nexus Studio 将 browser-use 当前的真实 Chromium 画面呈现在中间画布的临时「实时浏览器」页中。`BrowserLiveView` 是 noVNC 1.7 的独立适配组件，可替换为其他呈现传输，不改变工作流或 A2A 协议。

```
Web (Vue + noVNC) --同源认证 API--> Java (任务/权限/固化/调度)
       |                              |
       | 单次短期观看凭证               | A2A + 固化原有接口
       v                              v
Nginx /browser-view/socket -------> Browser Pool (OwnerRoutes / slot registry)
                                      |                 |
                            Browser Slot A      Browser Slot B
                              Xvfb / Chromium     Xvfb / Chromium
                              read-only VNC       read-only VNC
                              handoff VNC         handoff VNC
```

- Pool 不处理业务逻辑、不重复派发。OwnerRoutes 的 SQLite 保存账号到执行节点的亲和映射。初次分配均衡账号数量；扩容增加新 slot，不迁移旧账号登录态和归档。当前是单 pool 实例，后续可将亲和数据库、凭证存储和节点调度换成共享数据库/集群控制面。
- Slot 为独立非 root 容器，默认两个。每槽最多执行一个任务；超出容量进入有界队列。Xvfb、窗口管理器及 VNC 按任务创建，结束后销毁，而 Chromium 登录资料按账号和网站隔离持久化。不同并发任务不共享桌面，不将某人画面发送给另一个账号。
- 第一版固定槽是进程/活动会话隔离；同一槽顺序复用时，历史归档和 owner profile 由可信 worker 按账号隔离，不等同于不同信任域的独立文件系统。对不可信多租户、敏感登录态等更强隔离场景，应用层 owner 校验之外应使用每租户独立卷和执行节点，配合网络出口策略。不要把该版本描述为敌对租户安全隔离。
- 平台仍由 Java 检查网站授权、业务审批范围、固定工序版本和同一账号任务归属。浏览器域名白名单不能代替网络出口防护；企业部署必须限制浏览器网络访问到批准的目标及模型服务，不能让浏览器网络连接数据库、对象存储或管理接口。
- 控制权限独立于前端 `viewOnly`：Agent 执行时接到真正的只读 VNC 服务。登录/人工输入/核验待办时，服务端才发许可接管的短期凭证，并在继续前撤销所有控制连接。审批专用待办仍为只读并走既有明确批准，不把普通点击接管等同于批准提交。首次探索可请求在完成当前步骤后接管；固定重跑仅在既定人工检查点接管，避免破坏固定步骤。
- 关闭/切走临时画布即断开画面连接，不停止任务。任务终态时回到业务成果。不查看时无持续画面传输。队列及人工等待上限可配；超时记录失败/中止，不自动重复对外操作。

## 内部 Docker 部署（Linux/容器）

使用既有 `docker-compose.internal.yml`，新增 `browser-pool`、`browser-agent-a`、`browser-agent-b`。环境文件增补 `deploy/internal/env.example` 中 Browser Pool 部分，至少设置与 Java 共用的随机 32 字符以上 `BROWSER_AGENT_TOKEN` 和实际浏览器模型服务配置。若外接 HTTPS 反向代理，配置 `BROWSER_VIEW_ALLOWED_ORIGINS` 为真实外部站点 Origin（协议+主机+端口，无路径），并保留 WebSocket Upgrade。前端的 noVNC JavaScript 在前端构建时打包，无客户端安装。

```sh
docker compose --env-file deploy/internal/.env -f docker-compose.internal.yml build browser-agent-a browser-agent-b browser-pool java-api frontend
docker compose --env-file deploy/internal/.env -f docker-compose.internal.yml up -d browser-agent-a browser-agent-b browser-pool java-api frontend
```

浏览器镜像构建需要 Debian 软件源和 Python 软件源；公司镜像站可通过 `BROWSER_DEBIAN_MIRROR`（需包含 `/debian` 及 `/debian-security`）和 `PIP_INDEX_URL` 配置。离线环境应在同架构的已批准联网构建机上准备镜像后导入。

请先确认无活跃浏览器任务再升级。不要清理既有数据卷。新的路由数据库及 slot data 卷必须持久化、备份；旧独立服务的历史归档/profile 需要在停机期间迁移。可将其完整备份恢复到 `slot-a` 数据卷，使用 `python scripts/prepare-browser-pool-migration.py <旧数据备份目录> <新的路由SQLite文件> --slot slot-a` 先预览账号数量，再加 `--apply` 生成亲和映射；确认文件属主权限与容器运行 UID 一致（10001）。该脚本不修改原始归档、不覆盖冲突映射。新启动的空卷不会自动读取旧服务器数据。数据库中既有终态业务成果保留，已有平台归档固定版本可按原受控接口回放（必要时重新登录）。不可通过重新提交外部操作来迁移旧记录。

Linux slot 中 VNC 两端口只监听回环地址，容器不映射宿主端口；API 不开放公共网络。公开路由只有前端同源 `/browser-view/socket`，由平台校验账号和任务后发放一次性短期凭证。浏览器不能指定 VNC host/port。默认不传输剪贴板，密码直接在登录画面输入；禁止将登录截图或凭证当作普通成果归档。浏览器容器与数据库网络分隔，不挂载 Docker socket，也无需特权容器。部署方应评估浏览器版本安全性及网络隔离、数据保留策略。

## macOS 本地 Web 验证环境

本地 Web 不应继续使用 native 模式打开 Mac Chrome。将根目录 `.env` 设置 `BROWSER_AGENT_ENABLED=true`、`BROWSER_AGENT_MODE=remote`、`BROWSER_AGENT_URL=http://127.0.0.1:8004`。`scripts/start-local.sh` 会使用 `scripts/start-browser-pool-local.py` 启动两个 Linux 槽和资源池；Docker 安装仅在开发服务器上，不是用户客户端安装。已有 native 模式任务完成后再切换。首次本地迁移仅从旧归档复制任务及技术实现，不复制 Mac 浏览器登录 profile；远程 Chromium 需独立登录。保留旧原始归档及其 profile。未来 `stop-local.sh` 停止本地资源池，但不删除持久卷。

## 容量及扩容

初始 2 槽并发，每槽内存上限 2GiB、2 CPU（均可通过环境变量调整，非已压测容量）。默认每槽最多 16 个已接收/排队任务，等待资源和人工接管各最长 30 分钟；业务执行超时沿用已有边界。占用槽的人工操作会影响该槽排队，应根据使用情况调容量。平台定时任务仍走原固定工序，用户关闭浏览器也不影响服务器执行；登录失效时需要人工处理，等待超时停止。

新增节点：复制 compose 的 slot 模板，使用独立 volume、保持服务名及 slot id 唯一，在 `BROWSER_POOL_SLOTS` 追加 `slot-c=http://browser-agent-c:8003`，保持原有 slot ID 不变。旧账号固定在原节点，需要迁移时应停机、校验路由/归档/资料一致性后由管理员调整映射，而不是在连接异常时自动切走。后续可把静态注册替换为节点健康/动态资源调度器，而无需改变 Java RPC 和前端 viewer 接口。

## 验收

`worker-python/tests/test_browser_remote_view.py` 检查持久亲和、跨用户访问拒绝、只读/人工待办切换、权限撤销、单槽排队及安全暂停点。前端通过类型校验与生产构建。`scripts/verify-browser-remote-view.py` 使用独立合成 RFB 测试源验证真实 noVNC 前端、一次性凭证、WebSocket/TCP 链路及只读/接管切换（需要本地 Vite 服务与测试浏览器，绝不执行真实业务）。`scripts/verify-browser-remote-container.py` 验证真实 Linux Chromium 经 Xvfb、x11vnc、WebSocket 及 noVNC 的画面和实际鼠标输入；使用两个临时独立容器和本地合成页，不执行真实业务。`FINFLOW_DISPLAY_ONLY=1` 是显示传输隔离 smoke fixture，不包含 browser-use 模型循环；完整镜像默认使用真实 browser-use SDK 启动浏览器的合成执行 fixture。
