# Desktop execution boundaries

- 员工 WeLink CLI 的唯一执行位置是员工电脑的图形登录会话。所有手动查询、自动处理和发送只使用已授权的桌面助手及结构化设备队列。Web、Java、Python、桥接器、容器和调试服务器均不得运行或安装该 CLI，也不能保存个人登录态。不得改走共享账号、远程 shell、任意命令或服务端回退。
- 真实企业 CLI 命令转换保留在独立的本机适配工程。服务端可使用获批的企业事件 API、邮件和 WeTask MCP。没有本机条件时报告未验证项，保持离线状态。
- 改动后执行 `python3 -I scripts/check_welink_boundary.py`，不得删除或绕过检查。详见 [边界与验收](docs/desktop-boundary.md)。
- 个人网页操作必须使用 [员工电脑的独立浏览器](docs/browser-desktop.md)。禁止用服务器浏览器、共享登录态或远程调试端口作为离线回退。WebSocket 网关只转发已授权的结构化任务，不能下发命令行。升级需保留断线拒绝、人工接管和双端配对验收。
