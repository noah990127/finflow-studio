# Windows x64 离线桌面助手

## 员工使用

在工作台下载 Windows x64 安装程序，核对公司签名及摘要，双击安装。打开助手后核对工作台地址，输入一次配对码，在本机确认 YES，网页核对指纹并勾选所需权限。已配对的统一版可以覆盖升级。Windows 启动菜单提供助手与设置两个快捷方式。普通员工不需要管理员权限、系统 Python、Chrome、pip、Playwright 下载或额外修改 PATH。保留约 2.5 GB 可用空间供安装、升级和回退使用。

安装包内置 CPython 3.13.17 Windows x64、112 个锁定的依赖包、Playwright 的 Node 驱动和独立 ungoogled-chromium 159.0.8154.58。安装期间用临时配置运行沙箱浏览器，在离线页面执行一次点击。失败会停止安装，不会退回系统浏览器。版本更新由重新构建和分发安装程序完成。定期核对 Chromium、CPython 和依赖的安全更新。

企业登录、站点授权及用户模型访问依然需要组织的服务、证书和本人身份。WeLink CLI 与企业私有适配器仍由公司按内网规范提供，不分发登录凭据。安装包不会修改用户的默认浏览器，不在服务器上安装或运行这些组件。

## 构建机

使用已审核的干净代码、Python 3.11+（含 pip）、Go 1.26+、NSIS 3 Unicode，确保 makensis 已在构建机 PATH。先准备 Go 模块缓存。构建脚本可从 Linux 或 Windows 生成 EXE。

```sh
(cd local-agent && go mod download && go test ./...)
python3 scripts/package-windows-desktop.py --cache "$BUILD_CACHE" --version 1.0.0
```

首次构建获取 Python 官方嵌入版、ungoogled-software 发布的 Windows 压缩包和指定平台的 wheel，逐个校验 SHA-256。仅将构建缓存中的 python.zip、chromium.zip、wheels 和预置 Go 模块缓存带入隔离构建环境。发布目录必须与缓存分开。内网构建可用

```sh
python3 scripts/package-windows-desktop.py --offline --cache "$BUILD_CACHE" \
  --studio "$STUDIO_ORIGIN" --version "$VERSION" --windows-signer "$SIGNER"
```

不传 --studio 会在首次启动询问地址。--windows-signer 指向仓外企业签名工具，接受 sign-v1 和 verify-v1 加绝对路径，依次签署和验签后台助手、控制台主程序与最终 EXE。未指定签名工具的构建仅供隔离验证。不要绕过 Windows 的签名策略。NSIS 引导程序为 32 位，应用、Python 和浏览器为 x64。安装目录为 `%LOCALAPPDATA%\Databuddy\Desktop\app`，独立登录助手副本和配对文件由原有设备管理器维护。

## 发布和验证

- `artifacts/windows-desktop/` 下的 EXE 和 SHA256SUMS 是分发文件。保留文件名，接入[工作台下载入口](teamops-device-install.md)。只允许一个 Windows x64 包，发布新版本时更新部署端清单摘要。工作台后端验证后保存私有临时副本，按需流式发送。签名、证书和组合镜像的审批需按组织策略实施。
- 按[内网任务](teamops-unified-desktop-prompt.md)运行 Windows 实机验收和业务闭环。测试机应为独立的本地桌面用户。验证安装、重复安装、离线页面点击、一次配对、权限开关、自启、升级、退出及卸载。
- 升级运行环境时同时更新构建脚本的来源和摘要、内置版本自检、组件清单及对应的 Windows wheel 锁。重新解析 worker-python/desktop-browser-requirements.txt 的全部传递依赖，逐项审核后再更新 deploy/desktop/windows/requirements.lock。运行时没有联网安装机制。
