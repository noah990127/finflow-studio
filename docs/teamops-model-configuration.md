# 内网模型配置与验证

模型网关由内网运维维护，Worker 负责向指定端点发起请求。密钥、证书、模型名称和地址均放在产品仓库外。日常更新产品时沿用同一站点。若企业网关需要私有报文、动态签名或令牌交换，由内网独立网关负责转换。

## 工作台只需配置一个模型

个人与团队交互、会议纪要、项目规划、进展评估、决策草案、AI 成员、通用文本生成和新固定工序共用 Worker 的站点配置。已经使用 [工作台 Agent](teamops-agent-chat.md) 的部署不需要新增 API 密钥。先核对现有模型获准处理的资料类型和人员范围。若不允许发送会议内容，在升级前设置 `FINFLOW_TEAMOPS_MEETING_MODEL_ENABLED=false`。

工作台根据当前用户和工作范围授权。交互式 Agent 只能从当前授权的工具中选择。整理纪要、评估进展、生成建议等工作调用无工具的站点模型，不附带用户目录、会话凭据或 MCP 网关。AI 成员调用的业务工具由 Java 单独验证。个人会话切换 CLI 不会改动团队默认模型，私人材料不会因复用模型而共享。WeLink CLI 和浏览器仍只在员工电脑上运行。

### 使用已有的 OpenCode 配置

在 Worker 镜像内安装受控的 OpenCode v1。将已批准的供应商配置保留在仓外站点目录，给 Worker 运行账户提供只读权限。只在现有 `site.json` 的 `files` 下新增 `"opencodeProvider": "secrets/opencode-provider.json"`。挂载项变更经核对后按站点流程更新站点锁。部署工具只在 Worker 容器内设置 `OPENCODE_PROVIDER_CONFIG`。若使用已有的容器内受控路径，沿用该环境变量即可。

在现有 `site.env` 修改以下字段。将示例供应商和模型名换为已批准的实际值。

```dotenv
AGENT_ENABLED=true
AGENT_RUNTIME=opencode
OPENCODE_CLI_PATH=opencode
OPENCODE_MODEL=corp/chat
FINFLOW_TEAMOPS_MEETING_MODEL_ENABLED=auto
```

上例要求文件包含 `provider.corp`，其中 `options.baseURL` 为已批准的企业 HTTPS 网关。使用该供应商的鉴权机制，无需为每个功能复制一份密钥。不要在模型级别重写网关。兼容的 Chat Completions 网关可复用同一模型与鉴权直接流式生成。其他受支持配置通过隔离的 OpenCode 调用。禁止用真实资料做首次探测。

### 使用已有的 Codex CLI 配置

Worker 中配置 `AGENT_ENABLED=true`、`AGENT_RUNTIME=codex-cli`、`CODEX_CLI_PATH=codex` 和 `CODEX_CLI_MODEL`。提前为运行账户配置经批准的服务身份和网络出口。不要复制员工电脑上的授权目录。CLI 内置端点无法满足已有的精确 URL 限制，有该限制的组织应使用能核对端点的站点配置。生产应明确指定模型版本。

### 变更与回退

- 先升级全部 Worker，再升级全部 Java 副本与 Web。所有副本使用相同运行时与模型配置。避免在混用不同版本时开放推理流量。
- 会议开关 `auto` 仅在站点模型可用且用户授权时使用模型，`false` 强制使用本地规则。已有的 `false` 不会自动改变。组织停用、预算、任务角色和人工确认继续生效。
- 已经配置的 Java 模型地址继续限制资料可发往的端点。不能校验或地址不匹配时不发资料。换模型需核查数据授权、历史工序和站点锁。站点模型配置错误或不可用时禁止静默改用其他供应商或个人密钥。
- 新固定工序绑定 `workspace-text-v1` 快照。继续执行已发布的 `direct-api-v2` 版本仍需保留原端点和授权。迁移旧工序须复核、重新发布并核对真实结果。
- `AGENT_ENABLED=false` 关闭共享运行时。旧站点独立配置的 API 可以继续处理原有授权的工作。全面停用推理时也要撤销旧授权和相关业务开关。

## 旧 API 部署与历史工序

仅在保留历史版本或维护未启用站点 CLI 的旧部署时按下表配置。

| 企业网关支持的接口 | 固定工序和 AI 成员 | 对应的通用文本模型设置 | 站点挂载名 | 容器内密钥变量 |
| --- | --- | --- | --- | --- |
| Responses 流式接口 | `FIXED_MODEL_PROVIDER=openai` | `FINFLOW_LLM_PROVIDER=codex` | `openaiKey` | `OPENAI_API_KEY_FILE` |
| 兼容 DeepSeek 的 Chat Completions 流式接口 | `FIXED_MODEL_PROVIDER=deepseek` | `FINFLOW_LLM_PROVIDER=deepseek` | `deepseekKey` | `DEEPSEEK_API_KEY_FILE` |

Worker 追加 `/responses` 或 `/chat/completions`。如果请求路径含 `/v1`，基址应含 `/v1`。Responses 要支持 `response.completed` 和推理参数。Chat Completions 要支持 `stream_options.include_usage`、`thinking` 与正常结束标志 `finish_reason=stop`，部分 JSON 任务还会用到 `response_format`。两个协议都需要标准 SSE，固定推理禁用外部工具，工具由 Studio 执行并审计。

### 旧 API 站点配置

以 Chat Completions 为例。在现有 `site.json` 的 `files` 对象中合并以下项。不要覆盖其他服务已登记的挂载或更改原有项目名。

```json
{
  "deepseekKey": "secrets/worker-model.key",
  "workerCa": "trust/worker-trust-bundle.pem"
}
```

若系统证书库已信任该网关，可省略 `workerCa`。提供该项时，Worker 通过 `SSL_CERT_FILE` 使用 PEM 信任包，应保留所有业务需要的根证书。不要关闭证书验证。

在站点的 `site.env` 更新以下字段。使用真实批准的地址和模型名，避免同名变量重复。示例只给 AI 成员授权，不开启会议内容分析。

```dotenv
FINFLOW_LLM_PROVIDER=deepseek
FIXED_MODEL_PROVIDER=deepseek
DEEPSEEK_BASE_URL=https://gateway.example.invalid/v1
DEEPSEEK_CHAT_MODEL=approved-model
FINFLOW_CREW_MODEL_BASE_URL=https://gateway.example.invalid/v1
```

使用 Responses 时，将 `deepseekKey` 换为 `openaiKey`，按表切换两个 provider，并替换为 `OPENAI_BASE_URL`、`OPENAI_MODEL`。文件模式下清空同一供应商的旧明文设置。内网 Compose 的旧明文变量分别是 `FINFLOW_WORKER_DEEPSEEK_API_KEY` 和 `OPENAI_API_KEY`。旧环境若把 `DEEPSEEK_API_KEY` 传给浏览器 Agent，请单独核对其用途和授权，禁止把 Worker 的密钥分发给浏览器。

部署工具将站点中的密钥文件只读挂载到 `python-worker`，在容器内设置表中的变量。不要把 `*_API_KEY_FILE` 写到 `site.env`。独立运行 Worker 时，直接把该变量设为进程可见的绝对路径。普通文本文件只写原始密钥，长度 1 至 8192 字节，允许字节范围 0x21 至 0x7E，可附一个 LF 或 CRLF。不加空格、引号、变量名或 Bearer 前缀。授权容器中 Worker 用户读取，内网镜像默认 UID 为 10001。应通过文件所有权、ACL 或密钥服务限制权限，避免开放给所有本机用户。

Worker 启动时读取密钥一次。同时配置同一供应商的非空明文密钥和文件、文件不可读、基址或模型缺失会阻止启动。已运行进程不会自动读取新文件。轮换时更新仓外文件并重建相关 Worker，再核验后撤销旧凭证。仅轮换密钥不会改变固定工序的模型快照。变更地址、模型或固定推理参数后应按[固定工序说明](fixed-model-execution.md)重新发布受影响的版本。

## 授权边界

- 旧 API 部署中的 Java 功能按地址单独开通。`FINFLOW_CREW_MODEL_BASE_URL` 控制 AI 成员，`FINFLOW_TEAMOPS_EXECUTION_MODEL_BASE_URL` 控制独立规划、进展评估与旧版分类，`FINFLOW_TEAMOPS_DECISION_MODEL_BASE_URL` 控制决策草案。批准会议内容处理后才设置 `FINFLOW_TEAMOPS_MEETING_MODEL_ENABLED=true` 及 `FINFLOW_TEAMOPS_MEETING_MODEL_BASE_URL`。各地址必须和当前固定推理端点完全一致，包括路径和末尾斜杠。使用经批准的 HTTPS 地址。独立 Worker 仅允许本机测试使用 HTTP 回环地址。
- 本配置不授予员工访问其他人的文件或聊天记录的权限，也不会自动配置独立的浏览器模型、Codex CLI 登录或用户自定义会话模型。若现有 OpenCode 运行时复用 DeepSeek 文件密钥，需在受控配置中显式指定与 `DEEPSEEK_BASE_URL` 完全一致的 `provider.deepseek.options.baseURL`。
- 对网络出口、证书、模型日志、提示词留存和服务端访问权限实施独立管控。协议名和域名格式检查无法证明某个地址已通过企业审批。

## 验收与升级

先在产品根目录运行 `python3 scripts/studio_site.py check --site "$SITE"`。部署后，在目标 Worker 容器内执行以下命令。将 `APPROVED_MODEL_URL` 设置为运维独立核实的批准地址，不含账号、查询参数或片段。

```sh
python -m app.check_model
python -m app.check_model --expected-base-url "$APPROVED_MODEL_URL"
```

两条命令均离线执行，第二条同时核对地址。它们会在新进程中加载配置和密钥，不能证明旧进程已经轮换，也不会校验上游权限。获准真实调用后再运行以下命令。它会使用固定的无业务数据短文本进行流式推理，可能计费。

```sh
python -m app.check_model --expected-base-url "$APPROVED_MODEL_URL" --probe
```

对于没有显式网关地址的隔离 CLI，先核对模型、服务身份和出站策略，获准后才运行 `python -m app.check_model --probe --allow-cli-default`。不得用此参数绕过已有的地址限制。

退出码 0 表示对应步骤通过。非零退出时根据 `stage` 判断问题。配置失败检查密钥、容器读取权限和 provider，`base_url_mismatch` 表示地址与批准值不符，`inference` 失败检查服务连通性、证书、鉴权与流式协议，`unexpected_answer` 表示返回文字未匹配要求。命令不输出模型地址、原文、密钥或文件路径。最后从 Studio 实际发起[个人和团队 AI 成员任务](crew-tools.md)，核对结果、工具回执与文件权限。

### 给内网实施 Agent 的验收任务

沿用仓外站点的身份、服务模型和网络策略。核对已获批的数据范围，禁止把员工密钥、会话或本机授权目录复制到服务端。复用站点配置，不为新业务分别添加模型凭据。保持已有的业务停用开关、额度和地址限制。核对所有 Worker 副本的健康信息与快照。先使用非业务材料，确认日志中无原文、密钥和外部账号，才能进行真实业务验收。

构建 Java JAR 后，在能够通过本机回环地址访问受控 Worker 的隔离测试机上运行以下命令。将端口改成实际值。第一条只检查状态与无工具快照。第二条会启动独立的 Java 实例、创建临时 H2 数据库并用合成数据发起实际推理，须先取得模型调用许可。

```sh
python3 -I scripts/verify-workspace-model.py --worker-port 8001
python3 -I scripts/verify-workspace-model.py --worker-port 8001 --probe
```

第二条覆盖纪要与行动项提取、规划、进展评估、决策起草和个人 AI 成员。可加 `--only meeting plan` 指定子集。检查未授权时只用本地规则，已授权时若模型结果被拒则按失败记录。核对草案未实际派单。输出通过只表示调用和结构校验成功。另需人工核对内容正确性、任务归属、证据、实际费用和延迟。

再用测试账号分别进入个人和团队对话，检查当前用户授权的工具，验证组织停用、预算耗尽、切换组织、成员移除和端点不一致时无法访问。验证固定工序的发布、重跑、版本变化拒绝，以及旧快照仍指向原模型。内网 WeTask、WeLink、邮件和 SSO 需按各自的业务协议独立联调。报告按场景列出通过、失败和未测项，附脱敏请求号与修复后的复测结果。
