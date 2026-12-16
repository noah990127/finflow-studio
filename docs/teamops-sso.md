# Databuddy 企业统一登录与个人授权

## 员工操作

1. 登录页选择「公司账号登录」。短信、扫码或多因素验证全部在公司的身份提供方（IdP）页面完成。工作台不采集公司的密码、验证码、WeLink 扫码凭证。
2. 返回后先在账号设置核对个人用户名。新账号由团队管理员按职责加入团队和项目。
3. 仅在需要时，用本人账号重新配对本机助手。WeLink CLI 在本机登录。WeTask 仍走内网适配器、人员和项目映射与单独授权。统一登录不会给这些系统签发凭证，也不能证明本机 CLI 已登录同一人。内网助手应核对平台返回的稳定工号与获批映射，信息不匹配或不可核验时停止自动执行。
4. 共用设备上分别退出工作台和公司账号。退出工作台会清除当前浏览器的会话，已授权的助手需单独解除配对。

未配置统一登录的本地部署继续保留原有登录、设备和连接方式。

## 给内网管理员

当前支持单个受信任的 OpenID Connect 提供方。向公司申请保密 Web 客户端，使用授权码、PKCE S256、`client_secret_basic` 和 `openid` 范围。注册唯一的 HTTPS 回调地址 `https://studio.company.example/api/auth/sso/callback`，使用 GET 查询参数返回。要求提供方支持 RS256、单一受众和 nonce。仅支持自有扫码或 SAML 的环境可通过公司受信任的 OIDC 网关接入。

把以下结构写入仓库和 Web 根目录之外的只读私密文件。所有示例值需要替换。标识符严格区分大小写，`issuer` 应与 ID Token 完全一致。各地址须为 HTTPS，不能携带查询、片段或用户信息。公钥来自该发行方的可信发布渠道，为至少 2048 位 RSA 签名公钥的 SubjectPublicKeyInfo DER 标准 Base64，不含 PEM 头尾和换行。

```json
{
  "issuer": "https://id.company.example",
  "clientId": "studio",
  "clientSecret": "<由密钥管理系统注入>",
  "authorizationEndpoint": "https://id.company.example/authorize",
  "tokenEndpoint": "https://id.company.example/token",
  "redirectUri": "https://studio.company.example/api/auth/sso/callback",
  "publicKey": "<发行方签名公钥>",
  "identities": [
    {"subject": "immutable-subject-A", "username": "employee-a", "adoptExisting": false}
  ]
}
```

- 使用提供方在本客户端签发的唯一、永久、不可重用的 `sub`，不能用姓名、邮件或浏览器传入的工号猜测。用户名用 3 至 64 个英文字母、数字、下划线、点或短横线，首字符为字母或数字。`sub` 为 1 至 255 个非空格可打印 ASCII 字符。
- 保持 `FINFLOW_AUTH_ENABLED=true`、`FINFLOW_AUTH_SECURE_COOKIE=true`，单独安全生成 `FINFLOW_AUTH_JWT_SECRET`（至少 48 字符）和 `FINFLOW_AUTH_DEFAULT_PASSWORD`（至少 12 字符）。已有管理员密码不会被这些变量覆盖，启用前先更换旧密码并验证能独立管理。禁用测试账号并移除测试账号配置。
- 设置 `FINFLOW_AUTH_SSO_FILE` 为私密文件绝对路径。非容器环境由 Java 服务账号直接只读访问。使用内网 Compose 时在已有环境配置下执行下列命令，宿主文件会只读挂载到 Java 容器。
- HTTPS 网关与浏览器同源，Java 必须信任 IdP 的证书链，所有机器校准时间。禁止外层代理、审计与追踪系统记录回调查询串、认证请求头和凭证。随附 Nginx 配置已关闭回调访问日志。建议网关对登录发起请求设置限流。

```sh
docker compose -f docker-compose.internal.yml -f docker-compose.sso.yml config --quiet
docker compose -f docker-compose.internal.yml -f docker-compose.sso.yml up -d
```

## 迁移与撤权

1. 先备份并验证恢复流程。盘点旧绑定，停止所有实例和内网适配器的写入，核对在途外发。涉及密钥、账号清单或映射变更时，所有副本须使用同一版本配置再启动。当前公钥固定，需与 IdP 协调轮换时间并重新启动。
2. 旧 `default` 和引导管理员不得映射为员工。若曾共用，先解除旧设备和平台许可，清理旧扫描任务，轮换管理员密码及旧会话密钥。从连接器 `people` 中移除共享映射。给本人开新账号后，将真实工号关联到新用户名，重新核实项目权限、任务归属和历史 WeTask 链接。按业务逐条授权移交，保留历史审计，禁止将共用工作区整体改名交给某个人。
3. `adoptExisting: false` 新建普通用户，不自动授予团队权限。仅管理员确认已有普通用户确由本人独占、核对相关数据后，才可对该用户设为 `true`。迁移保留其原用户名和数据，清除本地密码，撤销旧会话、设备版本和未使用的邀请链接。若碰到同名账号、管理员、重用身份等冲突，启动失败。已绑定的身份和用户名不可相互替换。
4. 启用后只有清单中的普通账号可作为员工进行设备配对、工号及邮箱映射。未迁移的本地账号继续本地工作，管理员继续管理。旧共享设备和配对码失效，不会转交给新账号。重新配对后逐条确认自动化范围。留意已执行的外部动作无法由工作台撤回。
5. 离职先在工作台账号管理中停用用户，后续请求的会话和个人设备授权即失效。另在提供方和下游系统撤权，并清理连接器映射。移出清单并重启也会停用用户。重新加入清单后还需要管理员显式启用。关闭统一登录会停用已迁移用户，无法恢复其旧密码。需要还原迁移前状态时应在停写、核对新增数据后恢复完整备份。

## 验收与边界

`GET /api/auth/sso/status` 只报告开关。登录请求使用五分钟、浏览器绑定的单次状态，兑换授权码前原子消费。服务端校验签名、发行方、受众、nonce、签发时间、有效期和精确主体映射。工作台会话最迟在 ID Token 或本地会话期限中较早的时刻失效。不会持久化提供方访问令牌、刷新令牌或 ID Token。当前未接入目录同步、IdP 主动撤销通知和全局退出，仅在 IdP 停用账号不能保证现有工作台会话立即失效。

```sh
(cd backend-java && mvn -Dtest=OidcLoginTest,EnterprisePolicyTest,AccountLifecycleTest,AuthenticationIsolationTest,LoginThrottleTest package)
(cd frontend && npm run build)
python3 scripts/verify-teamops-sso.py
```

浏览器验证需 JDK 21、OpenSSL、Python 3.11+、cryptography、Playwright 和 Chromium。可通过 `--java`、`--jar`、`--dist`、`--chromium` 指定路径。脚本启动隔离的本机 HTTPS 测试发行方、实际 Spring 应用及 Chromium，覆盖窄屏、桌面、登录、越权拒绝、退出和回调重放。上线前需另用内网获准账号验证短信或扫码、密钥轮换、拒绝未登记员工、旧设备失效、两人数据隔离、真实 WeLink 与 WeTask 授权及离职撤权。
