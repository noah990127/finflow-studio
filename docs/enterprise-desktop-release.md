# Windows 桌面助手企业发行

运维人员在受控的内网构建机使用。初次接入交给[内网 Agent 任务书](enterprise-desktop-prompt.md)。已接入标准版单包渠道后，在审核过的干净产品工作树执行

```sh
python3 -IB scripts/enterprise_desktop.py publish --profile /srv/company-adapter/release.json
```

命令从当前提交离线构建一个 Windows x64 标准版安装包。它核对企业组件的签名，依次签署和验签登录助手、控制台程序和安装包，再切换工作台的下载版本。须先升级所有服务端实例和前端。企业助手自动检查，员工确认指定版本后才会下载并在校验通过后停止本机助手任务、安装并重启。首次覆盖、签名要求和实机验收见[企业助手更新与验收](teamops-desktop-update.md)。发布命令不拉取代码，不改变企业身份、数据库或模型配置。只在已授权的部署环境执行。内置 Compose 发布可能短暂中断 Java 请求，按公司的发布窗口执行。跨主机、集群或要求无中断时用仓外发布程序。

## 一次性准备

构建工具同[通用包构建](windows-desktop-release.md)，Windows x64 目标，Python 3.11+、pip、Go 1.26+、NSIS 3。提前准备经审核的 `python.zip`、`chromium.zip`、`wheels/` 和 Go 模块缓存。可以在独立依赖准备机上通过通用标准版构建填充缓存，产物不用于企业发行。内网脚本禁用 Go 模块代理，pip 只读本地 wheel 并逐个校验哈希。通用锁或运行时版本变化时，先通过公司依赖引入流程刷新缓存。

以下目录互相隔离。站点、发布目录在所有 Git 工作树之外，私有适配工程可用公司的独立版本库。严格限制能修改配置、工具、缓存、指针和产物的账号。对实际分发的二进制做内部代码审核、凭据扫描及许可审查，脚本无法判断编译进二进制的业务逻辑。

```text
/srv/studio/                         产品仓，只跟踪 codex/teamops
/srv/company-adapter/
    release.json                     机器本地发行参数
    desktop/adapter.exe              预签名的本机协议适配器
    desktop/welink.exe               可选，允许再分发的预签名 CLI
    desktop/root.pem                 可选，Studio 连接使用的公开 CA 证书链
    server/                          私有服务端工程，永不进安装包
/srv/company-tools/                  审核过的签名、验收和部署工具
/srv/build-cache/windows/            构建依赖
/srv/studio-site/
    site.json、site.env、site.lock.json
    desktop/current.json             发布工具管理的独立版本指针
    desktop/releases/<版本>/receipt.json
    desktop/releases/<版本>/packages/  仅标准版 EXE 和 SHA256SUMS
```

`release.json` 使用严格 JSON。以下为最小配置，把摘要替换为已审核且已签名的实际文件 SHA-256。不要在每次构建时自动认可目录中任意新文件。变更私有组件时走审批更新摘要，产品代码单独升级时沿用原配置。

```json
{
  "schema": "desktop-release/v1",
  "studio": "https://studio.example.internal",
  "protocol": "welink-cli/v1",
  "inputs": {
    "adapter.exe": "替换为64位小写十六进制摘要"
  },
  "aliases": [],
  "signer": "/srv/company-tools/windows-sign",
  "cache": "/srv/build-cache/windows",
  "channel": "/srv/studio-site/desktop"
}
```

- `inputs` 只接受上面三种固定文件名。实际 `desktop/` 必须与清单完全一致，每个文件独立、非链接，最大 96 MiB。仅支持 Windows x64 单文件原生 EXE。供应商 CLI 依赖其他文件或不允许再分发时，保持公司原有安装方式，让适配器在受管路径中验证并定位本机 CLI。不要打包整个目录或安装器。
- `root.pem` 只允许公开 CA，供桌面助手访问 Studio 的 HTTPS 与 WSS。不会导入系统证书库。浏览器访问内网站点、模型网关和 CLI 仍需按公司策略配置信任。SSO、WeTask MCP、邮件、服务端凭据、员工令牌、浏览器资料和签名密钥一律不进入安装包。
- `aliases` 为空时无法发送。获批后填不含个人信息的固定目标别名，最多 20 个。适配器负责在本机解析并校验别名。增加别名等权限变化需要重新配对。客户端授权和服务端审批仍生效。
- 可增配绝对路径 `acceptance` 和 `publisher`。站点目录及工具不能是符号链接。构建账号和流水线应串行使用同一发布目录。不要允许低信任的提交控制这些工具或访问签名密钥。

## 本机协议

企业版首次启动在员工交互式桌面用固定的 `adapter.exe identity` 读取实际登录账号，要求其返回的 account 与 Studio 配对响应的 actor 完全一致。若 WeLink 原始账号与工号不同，由私有适配器通过获准映射解析到同一个 Studio 用户名。不得直接照抄请求里的 expectedAccount。首次核验只提供身份查询，不把配对码传给适配器。

企业扫码与登录状态扩展请按[工作账号接入任务](teamops-work-accounts.md)实现。仅当本人允许时，助手才会调用交互式 `login`，该操作不属于可调度能力。

适配器支持单参数 `identity`、`list`、`import`，获批后可支持 `send`。输入输出按 [welink-cli/v1](../local-agent/CONNECTOR.md) 使用 stdin/stdout 单个 JSON。SEND 的 target 是获批的别名。不要依赖 PATH、当前登录终端环境变量、网络下发 argv 或远程命令。私有适配器应从自身程序目录定位随包 CLI，或使用公司受管安装位置。每次读取或发送前后都要核对本人身份。业务执行只在员工电脑发生。

助手前台和登录自启程序都固定企业策略摘要，校验受管文件，当前登录与配对账号不符时拒绝操作。标准版固定使用内置 Chromium 和助手专用的浏览器资料目录。相同协议、账号、位置和权限下更换签名程序不会主动更换授权。原有手工配置的设备仍用已批准的原配置，切换到受管方式需由员工先撤销、清除旧配对再配一次。变更组织地址、账号或目标权限前也要按此流程迁移。禁止复制设备文件。新企业安装版使用开始菜单配对，无需手填账号或预置个人 JSON。

## 工具接口

所有工具以独立进程执行，参数为分开的 argv，工作目录为工具所在目录。构建程序不执行适配器或 CLI。工具仅继承必要的系统路径、主目录和临时目录等环境变量。使用系统身份、HSM 或企业凭据管理器，禁止通过命令行或配置传密钥。退出 0 表示通过，其他值阻止本次操作。标准输出和错误默认丢弃，工具需自行保留脱敏审计记录。

| 程序 | 参数 | 职责 |
| --- | --- | --- |
| signer | `sign-v1 <EXE绝对路径>` | 原位 Authenticode 签名。依次处理登录助手、控制台助手和最终安装包。按企业策略使用时间戳 |
| signer | `verify-v1 <EXE绝对路径>` | 只读验证签名、信任链、有效期和获批发布者。对输入的企业适配器及可选供应商 CLI 同样验签。禁止仅凭文件名放行 |
| acceptance | `accept-v1 <packages绝对目录> <清单SHA256>` | 可选。提交到获批的 Windows 测试机，等待通过后返回。可读取同级上层的 receipt.json。不要在构建机执行桌面业务 |
| publisher | `activate-v1 <packages绝对目录> <清单SHA256>` | 可选。将已验证的标准版 EXE 与清单作为一个版本分发，服务端固定该摘要，滚动更新实际下载服务。必须幂等，接受上一版回退 |
| publisher | `health-v1 <packages绝对目录> <清单SHA256>` | 从实际下载服务核对 `windows-amd64` 目标、登录下载、文件摘要及各实例健康。失败必须返回非零 |

签名和验签单次限 300 秒，其余工具单次限 3600 秒。配置 publisher 时替代内置 Compose 发布，channel 是发布机本地的受保护状态目录。验收、激活与回退使用同一接口。首次发布尚无可回退版本，外部发布工具需自行确保失败不会影响原服务。未配置 acceptance 时脚本不会代替 Windows 真机验收。

## 历史发行目录处理

新版站点校验和 Java 下载服务会拒绝旧双包清单。企业发行工具也会拒绝包含额外文件的 `packages/`。如果原站点发布过此类清单，先按以下步骤准备新渠道，再切换服务。无需在员工电脑执行迁移。

1. 记录当前部署版本、清单摘要和恢复路径。将旧发行目录连同原清单、发行记录和指针整体只读保留。禁止原地删包、重写清单或修改旧指针。不要将旧目录作为新渠道的回退候选。
2. 使用独立的新发行目录和新版本号，按下节生成 `databuddy-local-agent-windows-amd64.exe` 和只列这一项的 `SHA256SUMS`。核对签名及 EXE 摘要，再独立核准清单文件的 SHA-256。核准值应与新 `receipt.json` 的 `sha256` 一致。`policy` 是企业策略摘要，仅用于核对受管组件。
3. 内置 Compose 渠道固定使用站点下的 `desktop/current.json`。若原位置已被占用，按站点变更流程把原渠道整体隔离为只读历史目录，为新渠道准备空的 `desktop/`，再按首次接入流程初始化。保留原站点项目名、持久卷和私有配置。外置发布器使用新 `channel` 和独立的分发目录。手工固定目录的站点按[下载入口说明](teamops-device-install.md#可选的工作台下载入口)同步更新只读挂载和单独核准的清单摘要。
4. 切换前验证新前端、站点脚本和全部 Java 实例能载入新清单。首次切换失败时按原站点恢复方案处理。新渠道发布过两个合规的连续版本后，才可在它们之间使用 `rollback`。

## 首次启用与日常操作

```sh
PROFILE=/srv/company-adapter/release.json
python3 -IB scripts/enterprise_desktop.py check --profile "$PROFILE"
python3 -IB scripts/enterprise_desktop.py build --profile "$PROFILE" --version v1-internal
```

在干净的 Windows x64 普通账号运行验收脚本。`$Installer` 为保留原名的 EXE 绝对路径，`$InstallerHash` 取自已核准清单中的 EXE 摘要，`$PolicyHash` 取自 `receipt.json` 中的 `policy`。验证签名、以 `-full` 结尾的发行标记、内置 Python 与 Chromium、重复安装和离线沙箱点击。随后按[业务验收任务](teamops-unified-desktop-prompt.md)验证真实配对、账号切换、自启、权限、会议和撤销。

```powershell
.\scripts\verify-windows-installer.ps1 -Installer $Installer -ExpectedSHA256 $InstallerHash -EnterprisePolicySHA256 $PolicyHash -RequireSignature -ExerciseLocks
```

### 内置 Compose 首次接入

先备份站点配置和原发行目录，核对新清单的独立批准摘要。在站点主机上执行以下命令生成首个指针。bootstrap 不会启动服务或覆盖已有指针。

```sh
python3 -IB scripts/enterprise_desktop.py bootstrap --profile "$PROFILE" --version v1-internal
```

在站点 `site.json` 的 `files` 中设置 `"devicePackages": "desktop/current.json"`，保留其他私有绑定。移除 `site.env` 中的旧变量 `FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256`。可在 `requires` 加入 `desktop-release/v1`，避免较旧的工作树误用该站点。按[站点接入流程](teamops-site.md)审核站点锁，首次锁定使用 `pin`，已有锁且接入项或所需协议发生变化时按审批使用 `pin --replace`。运行 `check --live`，通过后按变更流程部署。

Java 只读挂载 `packages/`，从外部指针获得独立批准的清单摘要。第一次切换到新机制时原手工分发包不会自动纳入历史。企业发行目录只接受 Windows x64 标准版和清单。如需同时提供其他平台的获准 ZIP，使用外置发布器在单独的分发目录生成总清单，独立核准其摘要，保留企业发行目录原样。

### 跨机或非 Compose 首次接入

配置 `publisher`，执行 `python3 -IB scripts/enterprise_desktop.py activate --profile "$PROFILE" --version v1-internal`。此模式无需 `bootstrap`。外部发布工具仅传输 packages，严禁把源文件、构建缓存或私有工具传到下载目录。

### 日常发布与回退

从获准的干净提交执行文首 publish。默认版本号是提交 SHA 前 12 位加企业策略摘要前 12 位。版本目录不覆盖，重复调用复用同一构建并核实线上状态。需要换签或在同一提交重新构建时，指定新的 `--version`。也可先 build，验收后 activate 指定版本。内置模式只更新现有 Java 服务，不重新构建或拉取镜像。服务端有产品升级时仍按站点升级流程处理。

```sh
python3 -IB scripts/enterprise_desktop.py status --profile "$PROFILE"
python3 -IB scripts/enterprise_desktop.py rollback --profile "$PROFILE"
```

`status` 核对本地指针、标准版安装包、清单及签名。rollback 仅切换安装包分发，不能降级已经安装的客户端。后续发布失败时会尝试恢复上一指针并重新加载服务，保留失败候选供排查。如果回退也失败，立即停止推广并核对实例。若构建机异常断电且遗留 `.publishing`，先确认没有并发任务，对照线上摘要和版本目录，再由管理员恢复，不可盲删。保留当前和上一版的完整发行目录，按公司保留策略清理更早版本。
