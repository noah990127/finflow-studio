# Windows x64 离线桌面助手

需要把企业私有适配器和公有 CA 一起交付时，使用[企业双版本发行流程](enterprise-desktop-release.md)。下文的通用构建命令不会加入企业程序。

## 员工使用

在工作台下载 Windows x64 安装程序，核对公司签名及摘要，双击安装。打开助手后核对工作台地址，输入一次配对码，在本机确认 YES，网页核对指纹并勾选所需权限。已配对的统一版可以覆盖升级。Windows 启动菜单提供助手与设置两个快捷方式。两个版本都无需管理员权限、系统 Python、pip、Playwright 下载或修改 PATH。保留约 2.5 GB 可用空间供安装、升级和回退使用。

| Windows x64 版本 | 浏览器 | 安装包 |
| --- | --- | --- |
| 轻量版（推荐） | 员工电脑已有的正式版 Google Chrome | `databuddy-local-agent-windows-amd64-lite.exe` |
| 完整版 | 随包提供的 ungoogled-chromium 159.0.8154.58 | `databuddy-local-agent-windows-amd64.exe` |

两个版本内置 CPython 3.13.17、Playwright 的 Node 驱动和相同的桌面业务代码。完整版保留全部 112 个依赖。轻量版从同一哈希锁中选择 104 个包，去掉未注册的 browser-use Gmail 扩展及配套 Google API 文档、部分 pywin32 帮助和测试文件，使用 LZMA 整体压缩。Studio 邮件、会议、WeTask 和模型接入仍走现有通道。更新 browser-use 时必须重新审核这些导入路径。

轻量版只在 Windows 已知目录 Program Files、Program Files (x86) 和本用户 LocalAppData 下查找 `Google\Chrome\Application\chrome.exe`。通过 Windows 本地缓存的信任链与签名资源内的厂商、产品名检查后才会使用。不查询 PATH、不下载浏览器、不接入已有 Chrome 窗口。Chrome 更新由本机管理。自定义目录、便携版、离线信任链不完整或策略限制时，自检可能失败。请由管理员核对策略，再决定是否使用完整版。

安装期间先检查 AI 模块和浏览器，以临时资料运行沙箱浏览器并在离线页面执行点击。通过后才停止旧助手并替换程序。切换版本前结束任务，直接覆盖安装，保留同一工作台的配对及自启选择。不要先卸载。两版的浏览器资料互相隔离，首次切换可能需要在助手窗口重新登录目标网站。定期核对 Chromium、CPython 和依赖的安全更新。

企业登录、站点授权及用户模型访问依然需要组织的服务、证书和本人身份。WeLink CLI 与企业私有适配器仍由公司按内网规范提供，不分发登录凭据。安装包不会修改用户的默认浏览器，不在服务器上安装或运行这些组件。

## 构建机

使用已审核的干净代码、Python 3.11+（含 pip）、Go 1.26+、NSIS 3 Unicode，确保 makensis 已在构建机 PATH。先准备 Go 模块缓存。构建脚本可从 Linux 或 Windows 生成 EXE。

```sh
(cd local-agent && go mod download && go test ./...)
python3 scripts/package-windows-desktop.py --cache "$BUILD_CACHE" --version 1.1.0
```

默认 `--edition both` 一次构建两个包并生成统一 SHA256SUMS。只需一种版本时使用 `--edition lite` 或 `--edition full` 并指定独立的 `--output` 目录。单独构建轻量版无需准备 chromium.zip。两个版本都先在临时目录完成打包与可选签名，最后才写入发布目录。不要在生产服务正在读取的目录中构建。

首次构建获取 Python 官方嵌入版、ungoogled-software 发布的 Windows 压缩包和指定平台的 wheel，逐个校验 SHA-256。仅将构建缓存中的 python.zip、chromium.zip、wheels 和预置 Go 模块缓存带入隔离构建环境。发布目录必须与缓存分开。内网构建可用

```sh
python3 scripts/package-windows-desktop.py --offline --cache "$BUILD_CACHE" \
  --studio "$STUDIO_ORIGIN" --version "$VERSION" --windows-signer "$SIGNER"
```

不传 --studio 会在首次启动询问地址。--windows-signer 指向仓外企业签名工具，接受 sign-v1 和 verify-v1 加绝对路径，依次签署和验签后台助手、控制台主程序与最终 EXE。未指定签名工具的构建仅供隔离验证。不要绕过 Windows 的签名策略。NSIS 引导程序为 32 位，应用与 Python 为 x64，轻量版也可检测标准目录中的 32 位 Chrome。安装目录为 `%LOCALAPPDATA%\Databuddy\Desktop\app`，独立登录助手副本和配对文件由原有设备管理器维护。

## 发布和验证

- `artifacts/windows-desktop/` 下的 EXE 和 SHA256SUMS 是分发文件。保留文件名，接入[工作台下载入口](teamops-device-install.md)。先升级 Java、前端和站点校验脚本，再分发双版本清单。工作台兼容仅含旧完整版的清单。发布新版本时更新部署端清单摘要。工作台后端验证后保存私有临时副本，按需流式发送。签名、证书和组合镜像的审批需按组织策略实施。
- 在已安装 Chrome 的全新 Windows 测试账号下，运行 `scripts/verify-windows-installer.ps1 -Installer $Lite -ExpectedSHA256 $LiteHash -OtherInstaller $Full -OtherSHA256 $FullHash -RequireSignature`。变量分别为两个原名安装包的绝对路径和受信摘要。脚本检查安装、同版重装、双向切换、文件摘要、签名、离线点击、系统 PATH 和未配对时的自启状态。只测单版可省略 Other 两项。
- 按[内网任务](teamops-unified-desktop-prompt.md)运行 Windows 实机验收和业务闭环。测试机应为独立的本地桌面用户。验证安装、重复安装、离线页面点击、一次配对、权限开关、自启、升级、退出及卸载。
- 升级运行环境时同时更新构建脚本的来源和摘要、内置版本自检、组件清单及对应的 Windows wheel 锁。重新解析 worker-python/desktop-browser-requirements.txt 的全部传递依赖，逐项审核后再更新 deploy/desktop/windows/requirements.lock。运行时没有联网安装机制。
