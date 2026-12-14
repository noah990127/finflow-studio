# Databuddy 桌面助手

在本人登录的电脑运行，通过 HTTPS 主动连接工作台。默认模式读取用户放进专用目录的会议转写，支持按日期查询和导入。直接查询 WeLink 或发送消息需要公司批准的本机程序，详见[本机连接器协议](CONNECTOR.md)。用户安装、首次导入与分发包说明见[安装指南](../docs/teamops-device-install.md)。

## 开发与试用

在本目录使用 Go 1.26 或更高版本。Windows 命令行将 `./local-agent` 换成 `.\local-agent.exe`。

```sh
go mod verify
go test ./...
go build .
./local-agent start
```

首次运行输入本人工作台的 HTTPS 地址、设备名和网页生成的一次性配对码。核对账号、组织、设备指纹和权限。如已由 IT 配置本机 CLI，还要核对程序位置、WeLink 账号和允许发送的目标。全部一致才在助手输入 `YES` 并在网页确认。终端隐藏配对码，切勿将其写进命令、脚本或日志。保持窗口打开，按 Ctrl+C 停止。

## 手动配置

使用自定义目录、连接器或内网 CA 时，按[配置说明](CONNECTOR.md)准备本机私有的 `welink.json`。以下命令从工作台根地址连接。系统已信任站点证书时省略 `--ca`，否则使用 IT 提供的 PEM 格式公开 CA 证书。

```sh
./local-agent pair --server https://team.example.com --name Work-PC --config welink.json --ca root.pem
./local-agent status
```

`status` 仅显示本机保存的配对信息。在网页检查身份、指纹及能力并确认授权后，执行 `./local-agent run` 即表示同意连接，不再提示输入 `YES`。勿使用他人设备或共用操作系统账号。地址只接受 HTTPS 域名和可选端口。客户端校验主机名和证书链，拒绝重定向。仅限本机回环测试，`pair` 和 `run` 均显式加 `--allow-loopback-http` 时可使用 `http://127.0.0.1:端口`。

设备文件位于当前用户系统配置目录下的 `Databuddy/local-agent/device.dat`。Windows 使用当前用户 DPAPI，Linux 和 macOS 使用 0700 私有目录与 0600 文件。自定义时为 `pair`、`run`、`status`、`forget` 指定同一个 `--state-dir`。目录不要共享或同步。配对会保存连接器配置文件的 SHA-256 和额外 CA 证书副本。修改配置或更换附加 CA 时，先核对未结外发，再撤销旧设备、停止助手、运行 `./local-agent forget` 后重新配对。`forget` 仅删除本机设备文件，配置和导出资料保留。

## 连接与故障恢复

- 无需入站端口。WSS 仅传递唤醒信号，工作请求始终由助手带设备凭据通过 HTTPS 领取。空闲时约每 15 秒轮询，断网后自动退避重连。服务拒绝凭据时停止。
- 串行执行任务，遇到临时网络故障只重试相同回执。列表和转写回执只保存在内存中，关闭窗口会中断传送，请先在网页核对任务状态。
- 外发前保存待核对状态，执行后更新为本次回执。重启先上报未结回执，不重放发送命令。本机记录任务编号，未结时还保存租约、状态和可能的回执编号，不保存消息正文。结果不确定时请在 WeLink 核实后再决定下一步。
