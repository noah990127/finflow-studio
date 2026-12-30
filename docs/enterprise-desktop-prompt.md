# 交给内网 Agent · 接入企业发行并验证下一次升级

你是 Studio 内网集成与发行负责人。请在获准的内网验收环境直接完成以下工作，运行真实构建、部署、测试和故障回退。保留现有工号 SSO、WeLink 本机 CLI、WeTask MCP、邮件、模型和证书接入。不得向外网仓推送，不覆盖工作树或生产配置，不向真实员工发送测试内容。未经批准不要切换生产流量。

## 交付目标

首次接入后，私有适配工程、站点和签名服务独立于产品 Git 仓。下一次拉取获准的 codex/teamops 提交后，运维只需运行一条固定的企业发行命令，即可构建并发布带公司适配的 Windows x64 标准版。每个发行版本只提供一个安装包，内置 Python 和 Chromium。员工无需配置 Python、命令行、工作台地址和个人连接 JSON。

## 1. 保护现有环境

- 先记录产品提交、工作树状态、部署拓扑、服务与数据卷、原分发目录及清单摘要，确认备份和回退版本。阅读 AGENTS.md、docs/enterprise-desktop-release.md、docs/teamops-site.md、local-agent/CONNECTOR.md 和 docs/desktop-boundary.md。
- 在单独的干净工作树检出已取回并获准的 codex/teamops 提交。禁止 reset、clean、强推和覆盖旧工程。找到目前能用的企业实现，先逐项实测其现状，再迁出到公司私有工程。若遇到通用接口缺陷，单独导出脱敏补丁和失败证据。不能每次拉取代码都重新打补丁。
- 工号登录、WeTask MCP、邮件和服务凭据留在服务端站点。只有用户自己的交互式桌面可以运行员工 WeLink CLI 或执行个人网页任务。禁止服务端运行 CLI、读取本地登录态、注入共享账号、关闭证书验证或用共享浏览器兜底。

## 2. 适配一次

- 在产品仓外建立 company-adapter/release.json 和独立 desktop/。使用 desktop-release/v1、welink-cli/v1，按发行文档填写绝对路径。desktop/ 只放经批准的预签名 adapter.exe、可选的预签名 welink.exe 和可选的公开 root.pem。公司 CLI 无再分发许可或需其他运行库时，沿用企业终端部署，适配器校验受管路径和发布者。私钥、密钥、个人配置、账号、Cookie、转写和日志绝不进入安装包。
- 把已验证的 WeLink 命令转换封装成 Windows x64 单文件原生适配器。每次只接收一个固定参数 identity、list、import 或经授权的 send，stdin/stdout 使用约定 JSON。读取当前真实 WeLink 会话，用获准的工号映射返回与 Studio actor 完全一致的 account，身份查询不能根据期望值伪造成功。每次操作核验 expectedAccount。不匹配、注销或切号时拒绝。仅按批准别名映射发送目标，未获批时 aliases 留空。禁止拼接 shell 命令。不要在服务器上调试该适配器。
- 接入企业 Authenticode 签名及验签工具 sign-v1、verify-v1，按公司策略核验发布者、时间戳与信任链。用验签后获批的文件生成 inputs 摘要并单独审核。不要把自动重新计算并接受任意新摘要作为升级步骤。
- 站点主机直接使用项目 Compose 时，channel 取站点目录下的 desktop。分机或集群时，按文档实现仓外 publisher 的 activate-v1 和 health-v1，使用受控发布系统传输签名后的标准版 EXE 和清单，固定摘要，滚动更新并检查所有实例，验证失败要能回到上一版。禁止复制整个私有工程到服务端。配置 acceptance 的 accept-v1 对接 Windows 真机或可还原的桌面测试机。把审批失败、签名失败、桌面自检失败和业务验收失败都转换成非零退出状态。

## 3. 构建和发布

预先准备 NSIS、Go、Python、经审批的 Windows 离线缓存和 Go 模块。把下列路径替换成真实绝对路径，按仓内文档执行。记录最终可复用命令。不要把通用构建产物直接当作企业包分发。

```sh
PROFILE=/srv/company-adapter/release.json
python3 -I scripts/check_welink_boundary.py
python3 -IB scripts/enterprise_desktop.py check --profile "$PROFILE"
python3 -IB scripts/enterprise_desktop.py build --profile "$PROFILE" --version internal-001
```

- 若原站点曾分发 Windows 双包，按[历史发行目录处理](enterprise-desktop-release.md#历史发行目录处理)先将旧目录和指针只读保留。旧清单会被拒绝。不得原地修改，在新渠道生成单包清单并独立核准其摘要。
- 首次接入按部署方式选择流程。内置 Compose 模式用 bootstrap 指定上面的版本，修改原 site.json 中的 files.devicePackages 为 desktop/current.json，清除旧的手工清单摘要，保留其余配置，按授权完成站点检查、锁定和部署。外置 publisher 模式用 activate 指定版本。按权限保留原渠道直至首次切换通过。
- 确认工作台已同步升级前端、Java 和站点脚本。验证普通员工登录后只有一个 Windows x64 安装入口，下载文件名为 `databuddy-local-agent-windows-amd64.exe`。核对 EXE 签名和 SHA-256、发行版本及 `receipt.json` 中的清单摘要，确认匿名下载被拒绝。内置发布只重建 Java 容器，不更换镜像，安排合适的变更窗口。首次配置后不要每次手改 site.env、site.json、Dockerfile、NSIS、Go 或 Python 通用源码。

## 4. 必须跑通的验证

请按[工作账号接入任务](teamops-work-accounts.md)完成本机扫码及 WeTask 个人委托适配。先按[首次连接任务](teamops-desktop-welcome.md)验证登录引导、自动配对和再次登录。再读 [Windows 企业助手后台升级](teamops-desktop-update.md)，将末尾的实机升级和故障验收加入验收流程。候选包上线前先在隔离同源验收站点完成标准版从旧版本到新版本的确认更新。必须验证只检查或关闭提醒时不下载不停止、用户确认后在执行任务时也能切换、回执不重复。不得以手动覆盖安装替代本项验收。

1. 使用未预装 Python 和 Chrome 的 Windows x64 测试机，以可还原的普通账号运行 `scripts/verify-windows-installer.ps1 -Installer $Installer -ExpectedSHA256 $InstallerHash -RequireSignature -EnterprisePolicySHA256 $PolicyHash`。分别传入 EXE 绝对路径、受信的 EXE 摘要与 `receipt.json` 中的 `policy`。核对首次安装、同版重装、离线浏览器自检、签名中的 `-full` 发行标记与私有组件一致性。
2. 两名获准员工、两台设备。一次配对、分项授权、重新登录电脑自动恢复。核对 WeLink 与工号不匹配时拒绝配对、切号拒绝执行、跨人访问拒绝、单项关闭互不影响、撤销后任务不再执行。已有旧手工配置的终端保留原审批，按需受控迁移。
3. 按 docs/teamops-unified-desktop-prompt.md 跑真实会议查询、周期会议转写、纪要、待办分派、WeTask 进度回写、审批后邮件发送、网页人工接管、超时重试与去重。只用授权测试群和邮箱。服务端无个人 WeLink 进程，机器离线不能触发服务端执行。
4. 故障演练。多放文件、修改一个组件、验签失败、并行发布、下载摘要不符都要阻止发布。让候选验证失败，核对旧版本仍可下载。再验证成功升级、显式 rollback、旧版摘要恢复和重新发布。回退工作台下载版本不会自动降级员工电脑。
5. 在另一份干净工作树检出下一个获准提交，沿用同一份私有工程和发行配置，只运行下面一条命令。确认新的标准版 EXE 与清单同时发布，旧员工不需因为程序版本变化重新配对。同一提交再执行一次，核实复用和健康检查。不要通过改产品源码掩盖兼容问题。

```sh
python3 -IB scripts/enterprise_desktop.py publish --profile /srv/company-adapter/release.json
```

把固定命令接入内网受控流水线或运维入口。交付脱敏报告，包括两个提交号、协议与工具版本、各次发行的 EXE 大小、文件摘要及清单摘要、签名验收、线上各实例状态、回退记录、员工操作步骤和以后唯一需要执行的命令。每个场景标记实测通过、失败或未验证。缺少真实凭据、许可或设备时明确列出卡点，禁止用文件导入、模拟结果或自签测试证书替代真实企业验收。
