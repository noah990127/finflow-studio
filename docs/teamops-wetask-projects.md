# 给内网 Agent 的任务 · 让工作台查到本人 WeTask 项目

本文只介绍本人目录查询。项目接入、增删改和进度写回请同时阅读[企业项目模式](teamops-wetask-workspace.md)。

请拉取 `codex/teamops`，在获准的内网验收环境更新产品、接入真实个人委托并跑通以下场景。沿用工号 SSO、原有配对和企业配置。公司特有的 MCP 逻辑放在现有仓外 WeTask 适配工程，禁止向外推送代码或输出凭据、工号和真实项目内容。

## 先核实数据来源

用现有 [WeTask 个人授权](teamops-work-accounts.md)路径取得当前租户下该员工的个人委托。查看内网文档和实际 MCP 工具定义，核实能否读取有效身份和本人参与的项目清单，确认成员关系、分页、超时、限流与撤销授权的语义。能验证账号登录，仍需单独验证列出本人项目的权限。

如果工具仅能返回企业目录，先核实能否在个人权限内确认成员关系。无法核实时返回不可用并报告缺少的能力。不得用管理员目录、可绑定项目白名单、团队已绑定项目、历史工单或假数据填充个人清单。不得使用共享账号、默认账号或从 WeLink 复用凭证。

## 配套升级

1. 备份数据库和当前版本，按[部署流程](teamops-production.md)更新所有 Java 实例与前端，核对 `team-connectors.sql` 中的 `team_wetask_project_read` 表与索引已生效。保留原有员工和项目映射。
2. 更新[内网网关](teamops-bridge-gateway.md)的 `deploy/internal/bridge.conf`。仅在专用受控入口新增 `POST /internal/teamops/{tenant}/wetask/projects/claim` 和 `.../projects/receipt`。确认公网与普通浏览器无法调用。工作台凭当前会话发起查询，浏览器不指定工号，也不持有桥接令牌。
3. 按[独立安装与升级](teamops-bridge.md#独立安装与升级)构建并安装桥接 SDK 1.2.0 或兼容版本。用安装后的虚拟环境运行 `python -I -m teamops_bridge contract`，确认 WeTask 同时包含 `check_account_once`、`list_projects_once`。保留账号核验、建单、进度和对账循环。无需重新打包桌面助手或在服务器上运行 WeLink CLI。

## 接入真实读取

在适配器内实现同步函数 `lookup_projects(employee_id)`，使用同一份已核验的个人会话完成身份读取与项目分页。

- 成功返回 `(actual_employee_id, rows)`。实际工号必须从上游独立获取，保持大小写和前导零。身份不符立即停止，返回实际工号和空列表，SDK 仅上报不匹配状态。
- 每条记录只保留 `{"key": 项目编号字符串, "name": 项目名称字符串}`。编号稳定、唯一，最长 256 个 UTF-16 代码单元，名称最长 160 个。排除控制字符。按编号去重，读到末页或 501 个不同项目再返回。SDK 超过 500 个时标明截断。只有确实查完且无项目时才返回空清单。
- 仅在明确需要本人登录或重新授权时返回 `None`。网络故障、权限不明、接口缺失、分页中断或无法核实身份时抛异常，SDK 将报告暂时不可用。一次租约 18 秒，建议上游总耗时限制在 12 秒内，留出回执时间。
- 按租户在独立受管循环中调用下列函数，用实际同步回调和停止事件作为参数。服务受限时按上游配额控制并发。不要记录载荷、上游异常原文、授权链接或个人项目。

```python
from teamops_bridge.v1 import BridgeError

def serve_project_reads(adapter, lookup_projects, stopping):
    delay = 1
    while not stopping.is_set():
        try:
            handled = adapter.list_projects_once(lookup_projects)
            delay = 1
            if not handled:
                stopping.wait(1)
        except BridgeError:
            stopping.wait(delay)
            delay = min(30, delay * 2)
```

## 验收并修复

1. 用两个项目范围不同的真实授权员工，分别从个人工作台和团队首页输入「我有哪些wetask项目」。与各自 WeTask 页面逐项核对本人项目和编号。另一区域只列当前团队可见且已绑定的工作台项目。个人清单不得出现在共享对话、其他员工或其他租户的结果里。
2. 在团队问答中追问「那未绑定的呢」「已绑定的呢」，验证只查工作台连接。点项目名称进入对应项目。测试「我有哪些项目」和「我负责的项目」，确认不依赖外部 MCP。核对服务不可用时团队已绑定清单仍能独立显示。
3. 验证空清单、缺少工号映射、未授权、账号不符、适配器停机、分页异常、撤销权限、双标签同时查询和过期回执。未授权时从批准的 WeTask 入口重新授权，再点「重新查询」。故障不可显示为零项目。访问他人的请求编号必须被拒绝。服务端请求 40 秒过期，完成后的结果保留 45 秒，过期数据每分钟清理。
4. 管理员首页应显示管理概览，成员首页应显示我的任务。桌面和 360 像素宽度验证「首页、任务、会议、项目、更多」，从「更多」进入决策中心、方法库和组织。回归现有账号检查与工作流，禁止用生产数据做写入试验。
5. 返回脱敏结果，列出产品提交、SDK 与 MCP 能力、账号角色、各场景实际结果、失败原因及修复、未验证项和回退步骤。若缺少上游授权或工具，明确报告阻塞点。产品侧可用 `scripts/verify-teamops-project-questions.py` 验证协议与页面，真实授权验收仍需以上步骤。
