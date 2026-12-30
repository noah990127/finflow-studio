# Desktop execution boundaries

- 员工 WeLink CLI 的唯一执行位置是员工电脑的图形登录会话。所有手动查询、自动处理和发送只使用已授权的桌面助手及结构化设备队列。Web、Java、Python、桥接器、容器和调试服务器均不得运行或安装该 CLI，也不能保存个人登录态。不得改走共享账号、远程 shell、任意命令或服务端回退。
- 真实企业 CLI 命令转换保留在独立的本机适配工程。服务端可使用获批的企业事件 API、邮件和 WeTask MCP。没有本机条件时报告未验证项，保持离线状态。
- 改动后执行 `python3 -I scripts/check_welink_boundary.py`，不得删除或绕过检查。详见 [边界与验收](docs/desktop-boundary.md)。
- 个人网页操作必须使用 [员工电脑的独立浏览器](docs/browser-desktop.md)。禁止用服务器浏览器、共享登录态或远程调试端口作为离线回退。WebSocket 网关只转发已授权的结构化任务，不能下发命令行。升级需保留断线拒绝、人工接管和双端配对验收。

## codex/teamops 每次改代码都要同步验收

- 产品变更与 [内网任务书](docs/teamops-workbench-agent.md) 的验收记录必须在同一个提交。改代码或测试前读 [增量验收操作手册](docs/teamops-acceptance.md)。业务变化时同步更新矩阵里的操作和可观察结果，保留原编号及既有记录。新增场景同步补充 `scripts/acceptance_impact.py`、关联关系、验证脚本和测试。
- 先暂存本次代码与测试，再用 `python3 -I scripts/acceptance_doc.py update` 的 `--summary` 和 `--verify` 写清行为变化、操作、预期及边界。漏掉的上下游用 `--extra` 增补。查看差异，暂存任务书，运行 `python3 -I scripts/acceptance_doc.py check`。若代码又变，重复生成并检查，禁止伪造实测或只更新日期。
- 提交前跑相关测试和桌面执行边界检查。推送前用 `python3 -I scripts/acceptance_doc.py check --base "$BASE" --head HEAD` 逐提交核对，BASE 是更新前已核实的远端版本。没有历史或映射时扩大验证，不猜测已通过。只提交脱敏验收要求，站点历史和真实证据永远留在内网。
