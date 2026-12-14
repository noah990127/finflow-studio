# Databuddy WeLink 桌面助手

用自己的电脑把已获准的 WeLink 会议文字转写导入 Databuddy。默认方式只读取专用文件夹里的导出文件，无需 WeLink 服务端接口、管理员权限或额外运行环境。需要能访问公司部署的 Databuddy 工作台，并有团队账号。要导入转写，还需要一个你管理的项目。

## 首次连接

1. 在团队工作台打开「WeLink 助手」，下载适合系统和处理器的 ZIP，展开「核对安装包 SHA-256」按文末说明校验。没有下载入口时，请从公司认可的渠道取得安装包和摘要。将整个包解压到个人目录，勿在压缩包内运行。Windows 双击 **Start.cmd**。Linux 或 macOS 在解压目录打开终端，运行 `./local-agent start`。
2. 核对网页上的组织、账号及工作台地址。在助手窗口输入同一 HTTPS 地址，例如 `https://team.example.com`，仅保留域名与可选端口。输入设备名，或回车使用「我的电脑」。
3. 确认助手显示的数据源。默认使用专用文件夹。若公司已预装 WeLink 本机 CLI，请先核对本机程序、预期 WeLink 账号、操作和目标别名。不熟悉的配置请先联系 IT。点击网页上的「生成配对码」，把 20 位一次性配对码粘贴到助手提示处并回车。输入时不会显示字符。配对码有效期 5 分钟，不要发送给任何人。
4. 核对助手和网页显示的组织、账号、设备指纹，再检查设备名与权限。默认只有「获取会议列表」和「导入转写」。全部一致才在助手输入 `YES` 并回车，再在网页勾选「我已核对设备指纹」并点击「确认配对」。有差异请退出助手并在网页点「拒绝配对」。确认也须在 5 分钟内完成。

**保持助手窗口打开**。网页版显示设备在线即可操作。按 Ctrl+C 停止。以后按第 1 步重新启动即可，助手会显示已绑定的身份及指纹并自动连接。它不会安装系统服务或设置开机启动。

## 试一次导入

已配置直接查询的用户请先在本机登录预期的 WeLink 账号，再从下方第 1 步开始。使用文件夹时，将一份允许处理的 UTF-8 纯文本放入助手提示的 `exports` 文件夹。按本机时间命名为 `年-月-日_时分_标题.txt`，例如 `2026-06-18_0930_项目例会.txt`。首次验证可只写一句虚构的会议记录。Windows 可将下表路径粘贴到资源管理器地址栏。

| 系统 | 默认导出目录 |
| --- | --- |
| Windows | `%APPDATA%\Databuddy\local-agent\exports` |
| Linux | `~/.config/Databuddy/local-agent/exports`，设置了 `XDG_CONFIG_HOME` 时以它替换 `~/.config` |
| macOS | `~/Library/Application Support/Databuddy/local-agent/exports` |

1. 在网页选择这台电脑和会议日期，点「获取会议列表」。助手按请求调用本机 CLI 或解析专用目录下的 TXT 和 JSON，向工作台返回当天的会议编号、标题、时间。不要将无关文件放在此目录。
2. 在目标会议点「导入转写」，选好「关联项目」，确认导入授权。是否允许组织配置的模型整理内容需单独选择。点「生成私密草稿」才会交回选中会议的转写。
3. 在「最近操作」点「打开草稿」核对内容。发布、派单另行确认。导入后本机文件仍保留，请按公司规定管理。

列表为空时，检查日期和扩展名。读取失败时，检查所有导出文件的编码、命名、重复编号和大小，详见[本机连接器说明](../local-agent/CONNECTOR.md)。默认助手不会登录 WeLink、抓取聊天或发送消息。直接查询或发送需要企业提供获准的本机适配器并重新配对。

## 停用、换机与排障

- 窗口关闭或电脑休眠时任务可能仍在排队。开机或唤醒后需保持助手运行。可在网页取消未执行的任务。WebSocket 断开时，助手继续通过 HTTPS 轮询。若持续离线，请核对工作台地址、系统时间、网络和证书信任链。
- 配对失败时先检查网页是否出现待确认设备。无法匹配本机指纹时请拒绝，再生成新码。有效期届满、设备丢失或不再使用时，在网页「设备管理 → 撤销授权 → 确认撤销」。换机请重新配对，勿复制本机凭据。
- 本机有待核对的外发时先在 WeLink 核实结果，避免重发。网页撤销后，停止助手并在解压目录运行 `./local-agent forget`（Windows PowerShell 使用 `.\local-agent.exe forget`）。该操作只清除本机凭据，保留配置和导出文件。用 `status` 替换 `forget` 可查看本机配对状态。删除解压目录不会撤销设备。
- 默认导出目录的上一级保存个人配置和 `device.dat`。Windows 使用当前用户的 DPAPI 保护设备凭据，目录访问控制依赖用户配置文件。Linux 和 macOS 以仅本人可读写的文件保存凭据。配置及导出均为明文。请使用受保护、不会共享或漫游到其他设备的个人目录。勿对外发送这些文件。

## 给 IT 的分发说明

- Databuddy 需启用个人设备连接，工作站能通过受信 HTTPS 访问 `/device/teamops/`，同一域名的 `/device/teamops/wake` 支持 WebSocket 升级时可更快唤醒。无需为电脑开放入站端口。不要记录配对请求正文、授权头或转写内容。
- **预装本机 CLI**。先按[本机连接器说明](../local-agent/CONNECTOR.md)部署已批准的原生程序。为每个系统用户单独准备 `welink-cli.json`，放在上表默认路径的 `exports` 上一级。Windows 例如 `%APPDATA%\Databuddy\local-agent\welink-cli.json`。限制 Windows 目录及文件的访问控制。Unix 下由该用户持有，目录权限 0700、文件权限 0600。配置 `expectedAccount`、`executable`、`commands.IDENTITY`、`LIST` 和 `IMPORT`，按审批选配 `SEND` 与 `targets`。账号由适配器在操作时核验，启动时显示的是预期值。登录凭据由本机受信程序管理，禁止写入配置、参数和发行包。
- 首次启动优先校验个人配置目录里的 `welink-cli.json`。文件存在但校验不通过时停止配对。未预装时才建立专用导出目录及 `welink.json`。不会从解压目录或当前工作目录自动寻找配置。已经配对的设备固定使用原文件及其摘要。更换数据源必须先在网页撤销旧设备、在电脑上执行 `forget` 后重新配对。
- 如需自定义目录或证书，可使用独立文件并手动配对。示例命令为 `./local-agent pair --server https://team.example.com --name Office --config /absolute/path/welink.json --ca /absolute/path/root.pem`，系统已信任时省略 `--ca`。手动执行 `./local-agent run` 即表示同意本机连接，不会询问 `YES`，务必先核对组织、账号、设备指纹及权限。更改配置或配对时指定的证书需撤销后重新配对。

### 构建和校验

从干净的仓库根目录使用 Python 3.11+、Go 1.26+ 和锁定的模块构建。首次构建需通过获准的模块源取得依赖。在备齐 Go 模块缓存的构建机上，可将 `GOPROXY` 设置为 `off` 离线构建。

```sh
(cd local-agent && go test ./...)
python3 scripts/package-teamops-device.py --version pilot-1
```

默认在 `artifacts/teamops-device/` 生成 `databuddy-local-agent-windows-amd64.zip`、`databuddy-local-agent-linux-amd64.zip` 和 `SHA256SUMS`。用 `--output` 指定新的分发目录。可重复使用 `--target` 选取平台，完整列表见 `--help`。构建包未做企业代码签名或 Apple 公证。上线前请在目标系统实测，按公司策略签名和分发，签名后重新计算包摘要。若系统拦截，请联系 IT，保留系统安全设置。

通过独立可信渠道发布摘要。下载者在解压前核对对应 ZIP 的完整 SHA-256。Windows PowerShell 运行 `Get-FileHash .\databuddy-local-agent-windows-amd64.zip -Algorithm SHA256`，Linux 运行 `sha256sum databuddy-local-agent-linux-amd64.zip`，macOS 使用 `shasum -a 256` 加文件名。摘要不一致时停止运行。摘要本身不能证明发布者身份。

### 可选的工作台下载入口

1. 将获准的 ZIP 和最终版 `SHA256SUMS` 放入独立目录，保持构建时的包名。清单每行包含小写 SHA-256、两个空格和 ZIP 文件名。不要把本机 CLI、个人配置或设备文件放入分发目录。
2. 在受信的发布环境执行 `sha256sum SHA256SUMS`，将输出的 64 位小写摘要单独固定为部署变量 `FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256`。用 `FINFLOW_TEAMOPS_DEVICE_PACKAGE_PATH` 指向已审批目录的绝对路径。
3. 在现有 Compose 部署参数后追加 `-f docker-compose.devices.yml`，确认 Java 服务能以只读方式访问文件。启动时服务验证清单和每个 ZIP 的摘要，校验失败会中止启动。发布新版时同步更换目录和已核准的清单摘要，再重启服务。未启用下载入口时，仍可通过公司软件中心分发。
