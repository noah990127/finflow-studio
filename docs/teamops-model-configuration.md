# 内网模型配置与验证

模型网关由内网运维维护，Worker 负责向指定端点发起请求。密钥、证书、模型名称和地址均放在产品仓库外。日常更新产品时沿用同一站点。若企业网关需要私有报文、动态签名或令牌交换，由内网独立网关负责转换，Worker 只接收下表中一个协议。

## 交互式工作台

个人与团队对话共用 Worker 的站点默认 CLI。先按[工作台 Agent 升级和验收](teamops-agent-chat.md)配置一次，核对两个入口的真实回执。下文用于固定工序、AI 成员和独立文本推理。仅使用工作台对话时无需新增固定模型地址。

## 选择协议

| 企业网关支持的接口 | 固定工序和 AI 成员 | 对应的通用文本模型设置 | 站点挂载名 | 容器内密钥变量 |
| --- | --- | --- | --- | --- |
| Responses 流式接口 | `FIXED_MODEL_PROVIDER=openai` | `FINFLOW_LLM_PROVIDER=codex` | `openaiKey` | `OPENAI_API_KEY_FILE` |
| 兼容 DeepSeek 的 Chat Completions 流式接口 | `FIXED_MODEL_PROVIDER=deepseek` | `FINFLOW_LLM_PROVIDER=deepseek` | `deepseekKey` | `DEEPSEEK_API_KEY_FILE` |

Worker 追加 `/responses` 或 `/chat/completions`。如果请求路径含 `/v1`，基址应含 `/v1`。Responses 要支持 `response.completed` 和推理参数。Chat Completions 要支持 `stream_options.include_usage`、`thinking` 与正常结束标志 `finish_reason=stop`，部分 JSON 任务还会用到 `response_format`。两个协议都需要标准 SSE，固定推理禁用外部工具，工具由 Studio 执行并审计。

## 站点配置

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

- 用到模型的 Java 功能单独开通。`FINFLOW_CREW_MODEL_BASE_URL` 控制 AI 成员，`FINFLOW_TEAMOPS_EXECUTION_MODEL_BASE_URL` 控制独立规划、进展评估与旧版分类，`FINFLOW_TEAMOPS_DECISION_MODEL_BASE_URL` 控制决策草案。批准会议内容处理后才设置 `FINFLOW_TEAMOPS_MEETING_MODEL_ENABLED=true` 及 `FINFLOW_TEAMOPS_MEETING_MODEL_BASE_URL`。各地址必须和当前固定推理端点完全一致，包括路径和末尾斜杠。使用经批准的 HTTPS 地址。独立 Worker 仅允许本机测试使用 HTTP 回环地址。
- 本配置不授予员工访问其他人的文件或聊天记录的权限，也不会自动配置独立的浏览器模型、Codex CLI 登录或用户自定义会话模型。通用文本模型、固定推理和交互式 Agent 运行时各有自己的配置。若现有 OpenCode 运行时复用 DeepSeek 文件密钥，需在受控配置中显式指定与 `DEEPSEEK_BASE_URL` 完全一致的 `provider.deepseek.options.baseURL`。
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

退出码 0 表示对应步骤通过。非零退出时根据 `stage` 判断问题。配置失败检查密钥、容器读取权限和 provider，`base_url_mismatch` 表示地址与批准值不符，`inference` 失败检查服务连通性、证书、鉴权与流式协议，`unexpected_answer` 表示返回文字未匹配要求。命令不输出模型地址、原文、密钥或文件路径。最后从 Studio 实际发起[个人和团队 AI 成员任务](crew-tools.md)，核对结果、工具回执与文件权限。
