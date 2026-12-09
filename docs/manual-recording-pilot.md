# 通用网页操作录制实验

这个实验是原工作流的一个浏览器技术组件，不另行规划业务工序，不替换 Agent 的规划、依赖、成果管理和业务验收。采用官方 Playwright Codegen，人直接操作真实业务页面，无需模型推断点击。当前为独立分支预览，尚未接到 Nexus 的正式工序调度器。

## 业务入口

1. 从当前工序进入录制（或直接输入业务网址），点击「打开网页，开始录制」。
2. 在打开的业务浏览器正常操作；不要在录制中填写密码、验证码。需登录时可先用「需要先登录」。
3. 返回录制入口，点「结束录制」。系统自动保存该操作的参数化组件，不要求重跑、不要求业务用户确认脚本。
4. 已保存的操作可选「准备再次执行」，仅在需要真正运行时才确认本轮新输入、附件和最终提交，业务结果仍由用户验收。无自动重复提交。

## 与原工作流的接口

规划者仍按现有逻辑生成技术组件及业务工序，只需把网页操作组件关联到既有工作流 ID 和工序 ID。预览支持入口 `/?workflowId=...&stepId=...&title=...&url=...`，自动预填页面与工序名称。创建接口 `POST /api/lab` 接受成对的 `workflowId`、`stepId`；结束录制时返回 `recording`（componentHash、stepCount、state、replayVerified、binding）。`GET /api/lab/{id}/recording/json` 和 `.../py` 返回独立的已录制组件；不会自动将父工序或全工作流标记完成。录制留存与重放验证是不同状态。只有完整重跑并通过业务验收的版本，才进入已验证组件库。记录以 hash 版本持久化，原始暂存文件删除，原输入值及本地附件路径不会写入组件。

## 启动及限制

- Python 3.12，安装 `pip install -r worker-python/manual-recorder-requirements.txt`，运行 `python -m playwright install chromium`。
- 在本分支运行 `scripts/start-manual-recorder-preview.sh`，打开 http://127.0.0.1:5186/。可用 MANUAL_RECORDER_PYTHON 指定既有 Python；服务仅监听本机，不改现有应用数据。
- 录制器当前在本机打开 Chromium 与官方 Inspector，业务人员只操作 Chromium。远程部署须接入现有授权图形桌面，暂不包含生产端集成。
- 支持单页、同源、常见浏览器操作。未知动作、多页弹窗、含登录凭据的地址、密码字段不自动转换；明确报告而非伪造可执行脚本。普通业务网址的查询参数、Hash 路由参数完整保留；重放限制同源，复杂 SSO/CDN 页面需另外验证。对于不支持的录制，仍需重新录制或技术适配。
- 本地模拟表单只用于验证，不对外发送。运行 `pytest -q tests/test_manual_recorder.py` 验证保存、绑定、版本及重放状态；真实浏览器验证脚本见 tests/manual_recorder_*_smoke.py。
