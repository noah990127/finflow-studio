# Windows x64 离线桌面助手

Windows x64 只提供一个标准版安装程序 `databuddy-local-agent-windows-amd64.exe`。本页介绍通用构建。需要随包提供企业适配器、公有 CA 证书链及后台更新时，使用[企业发行流程](enterprise-desktop-release.md)。

## 员工使用

1. 在 Windows 10 或更高版本的 x64 电脑上为安装、升级和回退预留约 2.5 GB 空间。从工作台下载安装程序，核对公司签名及 SHA-256，双击安装。使用普通账号即可，无需预装 Python 或 Chrome，也无需修改 PATH。
2. 安装程序在临时目录检查 AI 模块，并用内置 Chromium 的沙箱打开离线页面、点击按钮。自检通过后才会替换旧助手。覆盖安装只需确认一次，校验通过后会自动中断本机助手任务，保留同一工作台的有效配对和自启选择。已配对时不接受未获本人确认的静默覆盖。
3. 首次启动通用安装包时核对工作台地址，按[安装指南](teamops-device-install.md)手动配对。企业安装包支持[首次连接引导](teamops-desktop-welcome.md)。以后可从开始菜单打开助手或调整设置。

标准版内置 CPython 3.13.17、Playwright 1.66.0 及其 Node 驱动、ungoogled-chromium 159.0.8154.58 和锁定的全部 Python 依赖。助手使用独立的浏览器资料，不接入日常浏览器窗口，不修改默认浏览器。运行时不会联网安装组件。

企业登录、站点授权及模型访问仍需组织服务、受信证书和本人身份。WeLink CLI 和私有适配器由公司按内网规范提供。禁止分发登录凭据或在服务器安装和运行员工客户端。

## 构建机

使用已审核的干净工作树、Python 3.11+（含 pip）、Go 1.26+ 和 NSIS 3 Unicode。确保 `makensis` 在构建机 PATH 中。构建脚本可在 Linux 或 Windows 上运行。

```sh
(cd local-agent && go mod download && go test ./...)
python3 scripts/package-windows-desktop.py --cache "$BUILD_CACHE" --version 1.1.0
```

首次构建获取 Python 官方嵌入版、ungoogled-software 的 Windows 压缩包和对应平台的 wheel，逐个校验 SHA-256。默认输出目录是 `artifacts/windows-desktop/`，仅含标准版 EXE 和一行清单 `SHA256SUMS`。构建缓存、输出目录与线上分发目录须分开。内网构建前，按企业审批流程准备 `python.zip`、`chromium.zip`、`wheels/` 和 Go 模块缓存。为每次发行指定新的输出目录。

```sh
GOPROXY=off python3 scripts/package-windows-desktop.py --offline --cache "$BUILD_CACHE" \
  --output "$RELEASE_DIR" --studio "$STUDIO_ORIGIN" --version "$VERSION" --windows-signer "$SIGNER"
```

`--studio` 指定工作台的 HTTPS 根地址，省略时由员工首次启动输入。`--windows-signer` 指向仓外签名工具，接受 `sign-v1` 和 `verify-v1` 加 EXE 绝对路径。构建脚本依次签署和验签登录助手、控制台程序与最终安装包。未签名构建仅供隔离验证，保留 Windows 签名策略。NSIS 引导程序为 32 位，应用与 Python 为 x64。安装根目录为 `%LOCALAPPDATA%\Databuddy\Desktop`，活动目录根据[安装与版本切换](teamops-desktop-update.md#安装异常与版本切换)确定为 `app` 或 `app-b`，登录助手副本和配对文件由原有设备管理器维护。

## 发布和验证

1. 在可还原的 Windows x64 普通账号上验证安装，测试机无需预装 Python 或 Chrome。`$Installer` 为保留原文件名的 EXE 绝对路径，`$InstallerHash` 为该 EXE 经独立核准的 SHA-256。脚本执行首次安装和同版重装，检查签名、组件摘要、离线页面点击、用户 PATH 和未配对时的自启状态。

```powershell
.\scripts\verify-windows-installer.ps1 -Installer $Installer -ExpectedSHA256 $InstallerHash -RequireSignature -ExerciseLocks
```

2. 按[内网任务](teamops-unified-desktop-prompt.md)在员工测试桌面验证配对、权限、自启、升级、退出及卸载。企业安装包还需核验策略摘要和以 `-full` 结尾的签名发行标记，详见[后台升级](teamops-desktop-update.md)。
3. 保留 EXE 和 `SHA256SUMS` 的文件名，独立核准清单文件本身的 SHA-256，再按[工作台下载入口](teamops-device-install.md#可选的工作台下载入口)接入。旧双包清单会被拒绝。已使用该渠道的站点请将原发行目录整体只读保留，按[历史发行目录处理](enterprise-desktop-release.md#历史发行目录处理)重新接入，禁止原地删包或改写清单。
4. 定期检查 Chromium、CPython 和依赖的安全更新。升级运行环境时同步更新构建脚本的来源和摘要、内置版本自检、组件清单及对应的 Windows wheel 锁。重新解析 `worker-python/desktop-browser-requirements.txt` 的全部传递依赖，逐项审核后再更新 `deploy/desktop/windows/requirements.lock`。
