# Databuddy 桌面助手

Windows 企业标准助手直接在工作台点「连接 WeLink 和 WeTask」，核对工号和指纹后在电脑上确认一次。无需输入配对码或终端命令。详见[首次连接](../docs/teamops-device-install.md#windows-企业版首次登录)。

通用命令行版在本人登录的电脑运行，通过 HTTPS 主动连接工作台。网页默认选择「本机 WeLink CLI」，配对前须在本机配置并登录公司批准的程序。仅使用导出文件时，网页选择「转写文件夹」并用相应配对码，详见[本机连接器协议](CONNECTOR.md)。用户安装、首次导入与分发包说明见[安装指南](../docs/teamops-device-install.md)。

内网首次实施请参见[本机 CLI 适配任务书](../docs/teamops-welink-cli-intranet.md)。配对前可运行 `./local-agent check-cli` 校验登录身份，或加 `--date YYYY-MM-DD` 查询本人该日的会议数量。可用 `--config` 指定个人配置的绝对路径。此命令不读写配对、不连接工作台，不返回标题、身份或正文。已有个人配置保持原样即可。新接入的企业适配器可启用[独立版本校验](CONNECTOR.md#维护独立的适配器版本)，用 `./local-agent check-cli --require-protocol welink-cli/v1` 检查程序版本协议、已配置操作及当前账号。

## 开发与试用

在本目录使用 Go 1.26 或更高版本。Windows PowerShell 将 `./local-agent` 换成 `.\local-agent.exe`。Windows 测试登录自启请使用[打包脚本](../scripts/package-teamops-device.py)生成的完整 ZIP，单独 `go build .` 缺少后台程序和固定摘要。

```sh
go mod verify
go test ./...
go build .
./local-agent start
```

首次运行输入本人工作台的 HTTPS 地址、设备名和与本机会议来源一致的一次性配对码。终端隐藏配对码，切勿将其写进命令、脚本或日志。核对本人账号、设备指纹和权限。个人和各团队共用一次配对，工作授权按当前组织核验。如已由 IT 配置本机 CLI，还要核对程序位置、WeLink 账号和允许发送的目标。

全部一致后，在网页确认配对，并在本机选择运行方式。两步顺序不限。

- `YES` 同意连接并开启登录自启。助手通过 `POST /device/teamops/status` 确认授权为 `ACTIVE` 后才安装个人副本、添加启动项并在后台运行。看到成功提示即可关窗。旧版有效配对可退出旧进程，用新版 `start` 输入一次 `YES`，无需重新配对。
- `ONCE` 只在前台运行，按 Ctrl+C 停止，保留配对。不会设置登录自启。

## 管理后台助手

Windows 发行包双击 `Settings.cmd`，其他平台运行 `./local-agent settings`，查看本机状态并按菜单操作。以下命令管理当前用户默认目录的助手。

| 命令 | 效果 |
| --- | --- |
| `./local-agent status` | 查看本机配对、登录自启和后台运行状态。服务器授权及最近连接请在网页核对 |
| `./local-agent pause` | 停止后台助手，保留启动项，下次登录系统桌面时自动启动 |
| `./local-agent resume` | 立即恢复已开启登录自启的助手。此时 `start` 也可恢复，重复启动不会增加实例 |
| `./local-agent autostart disable` | 停止后台助手并移除启动项，保留配对 |
| `./local-agent autostart enable` | 明确开启登录自启并立即启动。需已有本机连接许可和有效网页授权，首次确认请用 `start` |
| `./local-agent forget` | 停止后台助手，移除助手自己的启动项、已安装的程序副本和设备凭据，保留配置与导出文件。先在网页撤销授权 |

启动项只在本人登录桌面时运行，不安装系统服务，意外退出后可手动恢复。系统策略可能阻止登录项运行，详见[各平台位置与重启验收](../docs/teamops-devices.md)。

## 手动配置

使用自定义目录、连接器或内网 CA 时，按[配置说明](CONNECTOR.md)准备本机私有的 `welink.json`。以下命令从工作台根地址连接。系统已信任站点证书时省略 `--ca`，否则使用 IT 提供的 PEM 格式公开 CA 证书。

```sh
./local-agent pair --server https://team.example.com --name Work-PC --config welink.json --ca root.pem
./local-agent status
```

在网页检查身份、指纹及能力并确认授权后，执行 `./local-agent run` 即表示同意连接，不再提示输入 `YES`。手动 `pair` 和 `run` 不添加启动项，`run` 仅在前台运行。勿使用他人设备或共用操作系统账号。地址只接受 HTTPS 域名和可选端口。客户端校验主机名和证书链，拒绝重定向。仅限本机回环测试，`pair` 和 `run` 均显式加 `--allow-loopback-http` 时可使用 `http://127.0.0.1:端口`。

设备文件位于当前用户系统配置目录下的 `Databuddy/local-agent/device.dat`。Windows 使用当前用户 DPAPI，Linux 和 macOS 使用 0700 私有目录与 0600 文件。目录不要共享或同步。配对会保存连接器配置文件的 SHA-256 和额外 CA 证书副本。修改配置或更换附加 CA 时，先核对未结外发，再撤销旧设备、停止前台助手、运行 `./local-agent forget` 后重新配对。

如使用独立状态目录，给 `pair`、`run`、`status`、`forget` 指定同一个 `--state-dir`。独立目录只能手动运行，`forget` 只删除该目录的设备文件。

## 连接与故障恢复

- 无需入站端口。WSS 仅传递唤醒信号，工作请求始终由助手带设备凭据通过 HTTPS 领取。空闲时约每 15 秒轮询，断网后自动退避重连。服务拒绝凭据时停止。
- 串行执行任务，遇到临时网络故障只重试相同回执。列表和转写回执只保存在内存中，停止助手会中断传送，请先在网页核对任务状态。
- 外发前保存待核对状态，执行后更新为本次回执。重启先上报未结回执，不重放发送命令。本机记录任务编号，未结时还保存租约、状态和可能的回执编号，不保存消息正文。结果不确定时请在 WeLink 核实后再决定下一步。
