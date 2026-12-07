# Browser Agent

独立的 browser-use Agent，通过官方 `a2a-sdk` 提供 JSON-RPC A2A 接口。平台不实现 DOM 定位、富文本编辑或点击循环。主 Agent 使用 `browser.delegate`、`browser.task_status` 和 `browser.finalize`。

## 运行

使用 Python 3.12 独立环境，不要把依赖安装到文档 worker。当前锁定 browser-use 0.13.14：该版本保留原生动作工具及步骤回调；1.x 改为运行 Python，不能不经隔离设计直接升级。

```sh
python3.12 -m venv .venv-browser-agent
.venv-browser-agent/bin/pip install -r browser-agent-requirements.txt
# 通过密钥管理注入以下配置后，从 worker-python 目录启动
.venv-browser-agent/bin/python -m uvicorn app.browser_agent.service:app --host 127.0.0.1 --port 8003
```

必填：`BROWSER_AGENT_TOKEN`（至少32字符，后端与独立服务一致）和 `BROWSER_MODEL_API_KEY`（也支持已有 `DEEPSEEK_API_KEY`）。默认 `BROWSER_MODEL_NAME=deepseek-v4-flash`、`BROWSER_MODEL_BASE_URL=https://api.deepseek.com`；DeepSeek 使用 browser-use 原生 ChatDeepSeek 适配器。模型必须支持图片与结构化工具输出；CLI 登录不是此模型 API 的凭证。显式指定本地浏览器，不使用 Browser Use Cloud。默认关闭 `ANONYMIZED_TELEMETRY` 和 `BROWSER_USE_CLOUD_SYNC`。

## 生命周期

- 委派本身无需人工确认，但网站安全授权独立于业务审批模式：启动前先检查入口、allowed_domains 及目标中明确URL对应的域名。未授权域名展示“允许访问”，按平台账号逐域名保存30天，可撤销；不是邮箱登录账号绑定，也不按整段任务目标计算授权。AUTO 不能绕过此检查。后端从任务读取审批策略，模型不能覆盖：AUTO 在任务范围内自动填写和提交；CONFIRM 在对外提交前请求确认。
- A2A `message/send` 创建任务，`tasks/get` 查询，`tasks/cancel` 中止。使用 SDK 的 Agent Card、请求校验和任务存储，不自造 A2A 协议。
- `input-required` 时前端显示继续按钮。按钮携带当前 `promptId`，恢复内存中的同一个 Agent/浏览器；不启动新 CLI，不重复登录。
- Agent 的 DOM、视觉、导航、输入和恢复全部使用 browser-use。平台扩展包含人工接管、任务状态、身份授权及显式数据绑定，不另写定位或点击引擎。
- 下载和PDF通过 A2A File artifact 返回，后端按用户鉴权下载；状态轮询不携带文件正文。单任务最多10个文件、合计20MB，避免大文件进入主 Agent 上下文。
- 请求键按用户绑定，重复请求不能启动第二个浏览器；相同键不得改变目标。任务读取/继续/取消按用户隔离。
- 人工等待上限24小时，不计入1小时有效执行时限。状态通过轮询刷新，当前没有宣称支持 A2A streaming。

## 当前边界

当前是本机单用户可见浏览器部署。共享服务器需要为每个用户部署独立浏览器容器和受认证的远程接管入口后才能开放。域名限制不是网络沙箱，生产部署必须另外配置网络出口策略。`allowed_domains` 可以包含明确的登录跳转域名，完整展示在任务审批中；不会默默放宽到全部网站。

任务授权是完整目标级别，不沿用旧系统的每次点击审批；模型仍可能偏离目标，因此高风险财务或不可撤销提交不应在没有业务专用校验的情况下开放。任意 JS、上传、文件读写和未知工具不向模型开放。

A2A运行态暂存在内存；重启不恢复正在运行的任务，不自动重放外部提交。Java保留任务映射、已获取的终态结果与原审批记录。成功和失败历史保存在私有数据目录；部署方应设置保留周期。旧 `browser_runner/engine.py` 仅服务已有查询导出工序。没有定时调度。

## 登录与执行恢复

人工待办使用 `LOGIN`（登录）、`INPUT`（人工填写）、`APPROVAL`（具体提交）、`VERIFICATION`（结果核验）类型。每次回执包含任务、待办版本、类型、确认时间和原请求。提交待办只能通过 `approve` 确认；普通 `resume` 不构成提交授权，旧待办不能确认新请求。Java 对人工控制事件和确认类型记录审计。此机制明确用户意思，不等于已经建立独立于模型的每次点击内容校验器。

启动时先检查页面登录状态，不再无条件要求已登录用户重复登录。二维码等不能确定的页面由 Agent 申请登录接管；不会从交还控制自动推断登录成功。`get_current_time` 提供指定 IANA 时区的系统时间，无需访问授时网站；其准确性依赖部署主机时钟。

`browser.delegate` 不再消费旧的整任务授权，而是检查 `browser_user_grant` 中当前 owner 的 DOMAIN 授权，重新启动服务后仍有效。修改日期、正文或任务描述不会重新申请同一域名；新增域名、过期或撤销后重新确认。完整任务所需网站必须由主 Agent 在调用前列出，禁止通配符隐式扩大范围；发现未知登录跳转域名仍会阻止访问，不会自动放开。固定重跑同样检查已保存脚本的网站范围，缺失授权时停止，不会绕过。AUTO 的业务提交回执标记 `source=execution_policy`，不是伪造人工点击。LOGIN/INPUT 仍暂停；CONFIRM 人工确认仍绑定待办版本并记录审计。运行中追加网站授权及实时撤销传播仍未实现，需中止原任务后重新授权启动；不能把域名拦截解释为登录问题。

登录配置按平台用户和入口域名隔离，保存在私有数据目录的 `profiles/` 下，目录权限0700，不进入资源产物或Git。默认每个用户每个域名使用一个账号环境；同站点多账号选择/删除连接的管理界面尚未提供，可在目标网站退出登录后换账号。保留的是自动化专用环境，不读取用户日常浏览器。SDK 0.13.14 会复制普通Chrome配置目录，因此托管目录使用其识别的前缀，升级SDK必须复测持久化行为。

`recovery.py` 扩展原生重放：每个动作执行前检查登录跳转、密码框和原生元素匹配；不满足时保持同一任务、窗口与输入，发布 `input-required`。主对话可“打开操作窗口”，该动作只激活原标签页、不恢复执行；“我已完成，继续”后重新检查页面，仍未登录就继续等待。二维码等页面未必能直接识别，找不到目标元素也会暂停，不伪称登录成功。

原生动作逐个提交，完成数及 dispatching/completed/uncertain 状态保存在私有 `*.checkpoint.json`。这用于现场恢复与审计，不是服务重启后自动重放的依据。已经发出的动作出现异常，结果可能已生效，因此停止且不重试；用户须核对实际结果。对外提交前仍核对账号及输入，最终仍需核验本轮结果。自动判断当前账号身份、跨进程续跑暂未实现。

## 工序技术产物与重放

固定执行的人工作业使用通用 `FixedInteractionService`，以执行编号绑定步骤、提供方、任务编号和待办版本。提供方通过 `FixedInteractionHandler` 接入，不把网站或浏览器判断写入工序控制器。浏览器适配器将 A2A `input-required` 投影为工序、技术步骤和业务步骤的 `WAITING_INPUT`；底层执行线程仍存活，数据库运行状态保留 RUNNING，重启恢复仍按既有中断策略处理。

直接执行工序时，“等待操作”“打开操作窗口”“完成，继续”出现在工序原有操作行，无需开启 Agent 对话。继续请求检查项目、会话、执行归属及任务和待办版本，旧页面不能恢复另一轮执行。等待期间每10秒检查窗口，单次检查上限5秒；窗口已断开则失败退出，不自动重新提交。网络读取失败显示状态未知，而不是声称仍正常运行。窗口断开与服务重启暂不支持跨进程续跑。

界面模拟回归：从根目录运行 `worker-python/.venv312/bin/python scripts/verify-fixed-interaction-ui.py`，验证不依赖对话框的继续入口、精确待办绑定和桌面/移动布局；不会调用真实网站。

成功任务先由 `finalization.py` 自动总结最终路径，再由 `procedure_v2.py` 校验并固化。旧版 v1 保持兼容，只绑定 `input.text`；新版 v2 保存引擎/工具版本、原生匹配信息、输出契约、绑定、审批模式及 SHA-256。新任务不向规划模型开放无来源的直接填写工具，填写和点击适配器仍调用原生 browser-use。

### 通用数据流 v2

- `workflow_input` 声明用户可编辑字符串参数；`workflow_time` 每轮读取时间和日期。
- `workflow_outputs` 返回名称与字段目录，长期工具回执保留成功状态及产物信息，避免 Agent 猜名称或反复导出。用户输入必须经引用连接到真实操作或产物，未使用的参数不能伪装成可编辑输入。
- `workflow_extract` 用固定提示词与 JSON Schema 提取当前页面数据；`workflow_transform` 用固定提示词处理绑定的数据，例如分类、总结、报告。两者只读且没有工具调用或重新规划权限，不替代已有 SQL/脚本执行器。
- `workflow_render` 使用 Python 标准库 Template 的 `${name}` 占位符。绑定采用 `{"source":"outputName","path":["field",0]}`，不执行表达式、Python 或 JavaScript。
- `workflow_fill` 将当前输出填入原生定位的字段；`workflow_click`/`workflow_keys` 声明 read/write 和稳定操作标识。同一运行的同一 write 标识不会重复派发。
- `workflow_tab` 通过不含会话参数的 URL 匹配标签页；当前标签页已在精确目标 URL 时沿用当前页；否则仅在唯一匹配时切换。目标缺失或歧义时给出不同的恢复提示，不复用旧 tab ID。
- `workflow_navigate` 支持绑定本轮网址，仍受浏览器域名授权限制，禁止在 URL 中嵌入凭证。
- `workflow_review` 展示本轮完整内容；CONFIRM 提交前核对数据版本，数据变更后重新确认；AUTO 沿用已有执行策略。
- `workflow_artifact` 导出绑定的 Markdown、文本或 JSON。PPT/其他文档继续使用平台现有固定文档渲染工具，不在浏览器服务复制实现。

`dataflow.py` 不依赖浏览器驱动，使用 jsonschema 做契约校验。发布时检查引用顺序、必填字段、索引保证、模板变量、输出类型、工具版本和副作用声明；运行时再验证真实值与大小。记录实际派发动作，部分批次只保留有凭据的已执行前缀，未执行尾部不进入脚本。只读提取失败可以排除；结果不明的写入不能自动清除。任意历史轨迹不会被猜测为正确数据流。

点击和填写等位置操作在实际派发前，从 SDK 当前使用的元素映射中记录精确匹配凭据；避免导航之后的批次历史遗漏元素。不根据坐标或旧截图推测缺失元素。自动整理先确定性修正规范化问题（数据步骤来源、JSON 参数、数组索引及最小长度约束、同一页面段内有凭据的只读导航），再进行原有严格校验；已持久化的候选可直接重新校验，减少对模型服务的依赖。旧记录缺少真正的元素凭据时仍不能自动发布，成果和原执行记录照常保留。

无法固化时保留非执行型 `*.candidate.json`，仅含步骤摘要和拒绝原因。自动整理模型可以修正数据处理步骤和绑定，但页面操作必须引用成功执行凭据，不能新增、删除、复制或重排已完成的对外操作。静态校验错误最多反馈三轮，只修改流程定义，不重新执行业务；缺少凭据或结果不明的写入仍会停止发布。不支持任意循环编译。

执行状态与固化状态分离：`FINALIZING`、`NEEDS_REVIEW`、`READY`、`PUBLISHED`、`REPLAY_SUCCEEDED`。自动整理后的新定义标记静态校验通过、来源执行成功、新定义首次执行和重跑均未验证；不伪造回放成功，不为验证重复发送或删除。保存原始历史、来源哈希、步骤来源与整理总结，支持追溯。

### A2A 技术组件交付协议

浏览器执行节点声明 `component-delivery-v1`，资源池只有在所有槽位都支持时才声明该能力。每个终态任务（包括失败、取消和服务重启）附加 `browser-procedure-handoff.json`，包含任务编号、独立业务状态、已经返回的动作、派发凭据、原始历史及草稿哈希、脚本状态和恢复边界。它不包含页面内容、原始输入值、附件字节或会话凭据。原始 SDK 历史和可供后续整理的完整私有草稿仍在执行节点的任务数据卷内。

成功且通过校验的脚本通过同一 A2A 任务的 `browser-procedure.json` 产物交付；后台编译完成后，读取同一 A2A 任务可以获得新脚本，不修改原终态交付记录。`VALIDATED_DRAFT` 和 `DRAFT_RETAINED` 都不是可执行脚本。失败、结果未核验或未知提交不会因收到草稿而被标为成功或自动重放。

Java 服务核对产物哈希、任务编号与原终态后，以 `BROWSER_HANDOFF` 技术资源独立归档，将版本引用写入原技术组件凭据；业务成果不包含此技术文件。旧任务如缺少交付记录，可通过 owner-scoped `tasks/get` 从原节点私有记录恢复，既不会启动新的浏览器任务，也不会重开网页。已有最终脚本仍沿用原脚本校验、参数绑定和归档机制。

已有完成记录通过 `/procedures/export` 在后台整理：首次返回 202 和 `finalizing`，同账号同任务合并请求，后续状态轮询读取归档结果并自动关联固定工序。模型推理不阻塞页面请求，也不会打开网页。文件与任务均检查归属；服务重启后可恢复中断的整理。发布前除了数据契约校验，也通过 SDK 原生历史解析器加载检查。

整理失败时保留具体原因；技术详情中的“重新整理固定工序”只重试整理，不重放业务。修正轮次携带上一版草稿和精确校验反馈，工具类型受限，不通过笼统错误反复从头生成。用户明确要求发送前确认时，即使原任务使用 AUTO，整理后的流程也保留确认要求。

平台在读取成功任务时归档脚本、可编辑输入文件、可读结果，并关联到原业务工序；脚本标记为 INTERNAL，只在技术详情中展示。首次归档自动发布 `browser.replay` 固定工具实现；已有其他实现时保留产物并提示合并，不覆盖原实现。重复读取不会重复创建资源或版本。历史成功任务可由后端在校验用户归属后调用内部 `/procedures/export` 补归档，无需重发邮件等对外操作。

“开始执行”沿用 FixedWorkService，读取参数文件当前版本并快照，调用 A2A 新任务。新工序将审批模式纳入不可变脚本及哈希；回放继承该模式，旧脚本缺失时保守使用 CONFIRM。AUTO 不额外要求确认输入；CONFIRM 回放前核对本轮完整输入。回放使用 SDK 原生 `load_and_rerun`，不调用规划模型；禁用失败重试、菜单补点击和重复步骤猜测跳过。结束后只读调用模型检查当前页面截图及本轮输入，不强制人工核验；无法证实成功时报告结果未核实，不按点击成功推断、不自动重发。保存原执行的脚本不等于重放已经验证。

私有数据目录中的 `*.procedure.json` 包含归属信息和不可变实现，须与平台数据库及资源文件一起备份和迁移。丢失时不会重新规划或静默回退。平台资源文件是可检查的技术产物，编辑其副本不会改变已发布版本；修改执行逻辑应重新设计、执行并发布新实现。

## 验证

通用绑定与固化测试：`tests/test_browser_dataflow.py`。本地原生浏览器回放验证：从根目录运行 `worker-python/.venv-browser-agent/bin/python scripts/verify-browser-dataflow.py`；首次录制与重放分别使用不同数据，断言页面回执和 Markdown 都变化，不访问外部站点。该脚本的提取模型是替身，DOM 操作和匹配使用真实 browser-use。

自动整理测试：`tests/test_browser_finalization.py` 覆盖失败探索与废弃草稿剔除、校验反馈修正、新数据绑定、未执行尾部排除、写入凭据约束以及后台去重和账号隔离。设置 `FINALIZE_WITH_MODEL=1` 运行上述本地浏览器脚本时，使用配置的真实模型总结记录，再以新数据原生回放；页面数据提取仍为替身，浏览器交互和最终流程整理是真实执行。

真实模型验证：`worker-python/.venv-browser-agent/bin/python scripts/verify-browser-flow-agent.py`，读取本地模型配置，只访问临时本地库存页。自然语言生成 v2 工序后，更换用户抬头和页面库存，再通过完整运行时重放并核验。成功结果记录在 `.run/browser-flow-agent-result.json`。此验证不代替 QQ 邮箱等真实站点兼容性测试，不会发送邮件。

核验使用当前页面 DOM/截图、本轮解析输出以及真实产物回执；产物存在不代表外部提交成功。重放参数优先于原目标中的示例值。v2 固化模型名称和提示词，不重新规划；读取的仍是本轮数据。页面状态验证：`scripts/verify-procedure-status-ui.py`，覆盖执行成功但固化失败、发布状态及桌面/手机布局。

`PYTHONPATH=. .venv-browser-agent/bin/python -m pytest tests/test_browser_agent.py`。状态机测试使用替身执行器验证协议、隔离、接管与取消，不等同于真实模型完成网站任务；真实网站回归需配置模型后单独运行，不能用通过单测代替。

本地真实回归：先在 `examples/browser-agent-check` 启动 `uvicorn app:app --host 127.0.0.1 --port 8767`，再从项目根目录运行 `worker-python/.venv312/bin/python scripts/verify-browser-agent.py`。它通过 A2A 请求真实模型操作普通输入框、数值框、富文本和提交按钮，模拟一次人工交还，并向测试站点核对只有一条新增记录、全部字段匹配。结果写入 `.run/browser-agent-verification.json`；不操作邮箱，不代表真实邮箱回归或完整平台 UI 回归。

2026-11-19 已使用 DeepSeek V4 Flash 通过上述真实回归。macOS 自动化配置使用 `--use-mock-keychain`，避免启动时访问登录钥匙串；本地 CDP 连接强制绕过环境代理，外部模型请求保留代理配置。

登录恢复真实浏览器回归：在根目录运行 `worker-python/.venv-browser-agent/bin/python scripts/verify-browser-login-recovery.py`。脚本自动启动本地登录站点，验证跨浏览器启动保留登录、登录失效暂停、未登录点击继续仍等待、原生重放不重复前序动作；不调用模型、不访问邮箱。单元测试另包含 `tests/test_browser_recovery.py`。

### Conditional successful steps

Read-only `workflow_click` actions can record `when_visible` (run only while an
exact visible element label exists) and `unless_visible` (skip when a destination
label already exists). Matching uses current interactive DOM labels/text, not
substring matches against historical page content. Conditions are evaluated before
historical element matching, so an absent popup closer does not block replay.
Unavailable DOM evidence stops the condition check. External write actions cannot
use these conditions and are never inferred to have succeeded by a skipped click.

The compiler preserves conditions from successful dispatched actions and marks
conditional click contracts as tool version 2. Older artifacts remain compatible;
no conditions are invented for old records. A saved procedure is still replay
unverified until a replay succeeds. Existing final outcome verification remains
required; a conditional skip is not proof of submission. Tests cover popup presence
changes, an already-open destination, preserved conditions through freezing and
binding, and rejection of conditional external writes.

### 固化失败的恢复

业务 Agent 可以通过 `browser.finalize(task_id)` 对已完成的原任务重新总结记录，工具不会委派或执行网页操作。同一 Agent 轮次的重复调用只查询进度，不重复启动整理。`FINALIZING` 表示后台整理中；仅 `savedProcedure.definitionId` 证明关联发布成功，脚本附件不能代替固定实现，发布也不代表已通过重跑验证。

CONFIRM 流程由编译器补全遗漏的确认环节：从当前输入与页面填写绑定生成预览，每次重跑动态取值；数据生成或字段填写变化后重新确认。已有显式预览一并保留。缺少可绑定内容仍拒绝固化；未知操作、改变目标、缺少成功凭据等校验保持不变。此阶段只生成后续执行所用的确认步骤，不会模拟用户批准或触发发送。

### 首次导航的网络故障

启动任务后、执行任何工作流动作前，首次打开入口页面遇到连接关闭、连接重置、网络变化或连接超时，最多额外重试两次，分别等待 1 秒、2 秒。每次使用新的原生导航事件，只重试入口页面，不重新执行整个任务。证书、访问策略、DNS、代理及未知错误立即停止，取消任务会中断等待。

失败使用 `INITIAL_NAVIGATION_FAILED`，提示目标域名、已识别的网络原因、尝试次数和“本轮尚未执行后续流程或发送操作”。提示不含 URL 查询参数或原始异常。后续点击、发送、固定工序回放和结果核验失败不进入此重试逻辑；此前已完成任务的结果不改变。验证：`tests/test_browser_navigation.py` 和 `tests/test_browser_agent.py`。

### 页面依赖发布门禁

`page-sequence-v1` 校验按顺序推演入口页面、导航、标签页替换/新建和切换。读取来源必须是当前页或已打开的唯一页面；填写、点击、键盘操作必须在对应页面执行。点击引发的跳转仅接受原始成功记录中的后续页面凭据，不能用下一步骤希望访问的页面代替证据。遗漏导航、替换后丢失的页面和歧义标签页会产生具体步骤错误。

检查覆盖自动整理、直接固化、旧脚本绑定、归档导出、后端发布和任务启动。静态通过不等于实际重放通过；无法通过的草稿保留为 NEEDS_REVIEW，不发布执行版本。修改输入后重新发布同样检查完整脚本；浏览器校验服务不可用时不跳过检查。

`POST /api/browser/agent-tasks/{id}/repair-pages` 接收 `expectedDefinitionId`，按原始成功记录补回缺失导航，创建不可变的新脚本修订和新工作版本。它不打开浏览器、不查询行情、不发送邮件；保留当前工作输入资源、其他步骤和旧版本，修复后的首次执行与重放仍标记未验证。只在有唯一成功导航凭据时自动修复，记录不完整时返回错误。内部 `/procedures/validate` 与 `/procedures/repair` 使用服务令牌和账号归属检查。

### 首次执行失败后的恢复

首次探索的操作凭据用于判断是否曾提交业务写入。未派发的只读尾部动作不会导致误判；缺失写入凭据、原生未知动作或人工介入记录等返回未知。已有历史可经内部只读评估接口判断，接口不调用模型或打开网站。平台根据该结果选择补齐业务、先核验结果或等待原任务结束。新一轮业务由用户主动选择，新增域名继续走正常授权流程。

### 动态搜索和整理失败诊断

`workflow_query(base_url, query_key, binding_json, new_tab)` 从本轮输入或前序提取的必填字符串字段构造公开搜索网址，按 URL 编码处理搜索词，不保存旧搜索值。模型首次探索需在逐条搜索前提取完整结构化列表；索引引用由 minItems 保证。历史单一公开搜索参数可根据实际导航凭据转换为绑定动作，搜索地址、参数名和标签页行为必须一致。含未支持参数或凭证的网址继续禁止直接固化。复杂网址应从本轮实际提取的 URL 绑定给 workflow_navigate。

固化模型调用失败时保留最近一次具体校验错误及异常类型，避免单独显示通用服务故障；日志不输出底层模型响应。整理与重跑仍是独立状态。

### 可重复执行契约（page-sequence-v2）

- 原始记录始终完整保留。仅当同一标签页有明确观察行为、已观察的路由往返及实际返回凭据，且未经过填写、取数、上传、确认或提交时，编译器才剔除该探索回路。其余必要页面操作保留真实来源；历史记录行不是本轮的数据绑定。
- 页面身份保留路径型 SPA hash 路由，去除查询参数和非路由锚点；每个页面操作执行前重新确认来源页面，仅允许切换到唯一已打开的目标页。旧版本仍有兼容读取，归档修复可从原始成功记录生成新版本。
- 固定动作在派发前遇到无法定位的页面/控件，只有全部前序动作都明确属于观察或内部数据处理、未填写/上传/确认/提交时，才允许一次保留原目标、审批策略及本轮输入的重新规划。已经派发或结果不明的操作绝不重跑。
- 重新规划成功属于恢复执行成功，不等于原脚本重放验证通过；新轨迹和候选脚本独立保留，既有版本保持不可变。
