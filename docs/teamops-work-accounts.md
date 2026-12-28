# 给内网 Agent 的 WeLink 与 WeTask 工作账号接入任务

请拉取 `codex/teamops`，保留现有工号 SSO、仓外签名配置和企业适配。先在获批内网验收环境完成下列接入和实测。不得向外推送、擅自发布生产或把凭据写入产品仓。企业实现保留在两个仓外适配工程，后续升级继续使用原有发布命令。

## 1. 先核实真实接口

对照公司供应商文档和已接入代码，确认企业 CLI 受管安装位置、发布者、状态返回码、本人身份查询和官方扫码入口，以及 WeTask MCP 个人授权委托、身份查询和授权页。记录脱敏的版本和可用能力。不要凭名称猜命令。工具清单、进程存在、可连接、SSO 成功或服务账号在线只能证明对应环节。不得复用任一系统的密码、二维码、Cookie 或令牌登录另一系统。

## 2. 员工电脑上的 WeLink

只修改仓外签名适配器，使用员工当前 Windows 交互式会话。禁止在 Java、Python、容器、服务器、桥接服务或 CI 中安装和调用员工 CLI。桌面程序校验受管包后，调用固定的 `adapter.exe identity`。沿用 [welink-cli/v1](../local-agent/CONNECTOR.md)，每次只从 stdin 读取一个请求，结束时只输出一条严格 JSON。

- 真实登录有效时，沿用原来的 `account`、`protocol`、`operations`。将本机真实登录人规范化成 Studio actor，确认与组织名册对应，不能回显请求中的身份作为证明。已登录时不展示二维码。
- 确认受管位置确实缺少 CLI 时，返回 `{"protocol":"welink-cli/v1","state":"CLI_MISSING"}` 并退出 0。提示从公司软件中心安装。若签名或受管文件损坏，停止并修复企业包，不搜索 PATH 或下载任意程序。许可允许随包分发时，优先将验签通过的 CLI 纳入 Windows x64 标准版企业安装包。
- 官方接口明确要求重新登录时，返回 `{"protocol":"welink-cli/v1","state":"LOGIN_REQUIRED"}` 并退出 0。断网、超时、拒绝访问、接口异常或未知的登录态均返回非零。不得把诊断、密钥或扫码内容写到输出流和日志。
- 实现固定的 `adapter.exe login`，输入为同协议的 `LOGIN` 请求，仅含 protocol、operation、jobId。仅在本人确认后由桌面前台调用，禁止作为可调度任务或业务能力声明。适配器在本机显示官方登录窗口或在自己的原生窗口展示真实二维码，等待用户授权，最长 3 分钟。登录态只交由官方组件保存。成功时 stdout 留空并退出 0，取消、失败、超时返回非零并关闭遗留窗口。助手会再次执行独立的 IDENTITY，只有身份匹配才继续。禁止把 QR、登录 URL 或任意可执行参数交给网页。
- 首次身份核验在登记设备之前进行。配对后，工作台用当前电脑和当前账号的记录匹配，再通过 `127.0.0.1:47831/v1/account` 读取有限状态。相同探测结果在本机复用 5 秒。该接口不能触发扫码。只有固定的 `databuddy-assistant://welink/` 可从网页唤起本人确认的登录流程。没有运行中的已授权助手时先恢复助手。后台任务和重试不能自行弹登录窗口。

## 3. WeTask 个人授权

1. 使用企业策略的 `wetaskToken` 和 `people[Studio用户名].employeeId`。通过 [企业入口](../backend-java/src/main/java/com/finflow/studio/runtime/CompanyPortals.java) 在站点外部文件中设置 `links.wetask` 为获批个人授权页，`links.welinkHelp` 为本机安装说明。格式为 `{"version":1,"links":{"wetask":"https://auth.example.org/wetask","welinkHelp":"https://help.example.org/desktop"}}`，替换为真实内网 HTTPS 地址。个人授权页应根据公司 SSO 会话确认本人、校验回调和 state，使用企业既有凭据保管服务持有和撤销个人委托。禁止 URL 携带用户或票据。
2. 升级全部 Java 实例、前端以及 [桥接网关](teamops-bridge-gateway.md)。只在专用入口开放租户下的 POST `wetask/account/claim` 和 `wetask/account/receipt`。升级 [桥接 SDK](teamops-bridge.md) 到 1.2.0 或兼容版本。核对 contract 包含 `check_account_once` 与 `list_projects_once`。另按[个人项目查询](teamops-wetask-projects.md)更新网关并接入独立的项目查询循环。在已有 WeTask 适配器中添加独立的只读核验循环，不改变外发、回传或对账流程。
3. 提供同步回调 `verify_personal_employee(employee_id)`，按租户和工号定位本人已批准委托，调用真实只读身份接口。返回上游实际有效身份映射的工号字符串。若明确未授权或授权已过期，返回 None。遇到超时、权限不足、只有服务账号、身份不可验证等情况抛异常。绝不直接返回输入参数，绝不使用管理员身份兜底。上游超时控制在 10 秒内。
4. 将下列代码接到现有适配器的常驻调度。使用已完成租户绑定的 `teamops_bridge.v1.Adapter`。有积压时继续处理，空闲时短暂等待。根据上游限流配置有界并发。每个核验租约 20 秒，请求总有效期 45 秒，过期或重复回执会拒绝。桥接异常时仅记录脱敏指标并退避。核验不能创建任务或修改授权。

```python
from teamops_bridge.v1 import BridgeError

def check_personal_accounts(adapter, verify_personal_employee, stopping):
    while not stopping.is_set():
        try:
            if not adapter.check_account_once(verify_personal_employee):
                stopping.wait(1)
        except BridgeError:
            stopping.wait(5)
```

5. 只有本人委托经验证且工号匹配才能显示已连接。Studio 只短暂缓存设备、工号摘要和状态，成功最多 120 秒，失败最多 30 秒，设备撤销时清除。用户在企业授权页确认后工作台自动复查，最长约 3 分钟，也可以手动重试。授权关系由企业服务维护。现有业务仍需逐次检查有效委托和项目权限。个人账号授权不代替项目绑定，不得据此批量发布任务。

## 4. 发布与验收

- 按[企业发行流程](enterprise-desktop-release.md)核验本机组件签名，重建并签署 Windows x64 标准版安装包，验证新装及空闲升级。沿用[首次连接验收](teamops-desktop-welcome.md)，测试新旧版本混用、浏览器本机访问被拒绝和手动配对。旧版适配器只返回普通错误时应显示无法核验，不能推断缺少 CLI 或强制登录。
- 两名员工、两台电脑，在个人和团队首页验证。覆盖 CLI 缺失、已登录、扫码成功、取消、超时、工号错误、过期后重新扫码、端口冲突、多浏览器、开机自启和权限撤销。已登录不得再次扫码。之前已选择另一台电脑时仍需本人确认切换。
- 分别验证 WeTask 已授权、未授权、授权过期、服务账号、错工号、组织映射错误、桥接中断、重复回执、并发领取、用户被停用和设备被撤销。核对两项授权可独立完成。用批准的测试项目验证本人会议查询、授权导入、任务发布与进展回传，避免在生产中试发。检查普通员工在连接和授权之外没有被动获得新的权限。
- 提交脱敏验收记录，列明版本、场景、观察结果、缺陷修复和无法验证项。禁止记录真实工号、设备指纹、二维码、聊天、会议内容或凭据。无法完成时给出缺失的官方接口或环境条件，禁止伪造成功结果。
