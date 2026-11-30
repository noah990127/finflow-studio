# 业务应用成果演示

业务应用采用一个自然语言输入入口，右侧全局 Agent 保留独立对话，优先展示业务工序的 PRIMARY 成果；同一优先级按技术步骤倒序选择，底稿和过程资料仍可展开。失败或未结束的新执行不会覆盖上次成功成果。

## 本地演示

启动项目后执行 `worker-python/.venv312/bin/python scripts/seed-business-app-demos.py`。脚本使用已有 test1 测试账号，通过正式接口创建独立模拟项目，不执行邮件或网站提交。入口和执行编号保存到 `.run/business-app-demos.json`。已存在时复用，不重复创建。

- **项目管理**：自然语言 → 本轮变更 → 保存 Excel → 从本轮底稿生成任务视图。支持 WBS、看板、甘特图、筛选；底稿作为辅助成果。可说“把批量导入问题修复标为已完成，进度改为100%，其他任务保持不变”。
- **呈现示例**：分别生成图表、Markdown 周报、Mermaid 流程、HTML 概览、Word 交付说明、PPT 汇报、Excel 底稿，七道业务工序均通过真实固定执行引擎生成。示例只预置输入任务，图表与正文不写死；先更新底稿，再依据本轮数据生成全部呈现。两个演示各用独立底稿。
- `scripts/verify-business-app-ui.py` 检查真实页面、移动布局及 OnlyOffice 文档加载。

## 扩展协议

固定工具 `presentation.render(document)` 将版本化 JSON 保存成 `.view.json` 成果。文件与执行记录沿用现有资源访问权限和版本机制。示例见本目录文件。

| type | 数据 | 呈现能力 |
|---|---|---|
| tasks | tasks 数组，id/title 必需，parentId/owner/status/start/end/progress 可选 | Element Plus 树形任务表、看板、ECharts 甘特图 |
| chart | chart.kind 为 bar/line/pie，labels 与 series[].values 等长 | ECharts 图表 |
| markdown | content | marked + DOMPurify |
| mermaid | content | Mermaid strict 模式 |
| html | content | 隔离 iframe，禁止脚本、表单和远程资源 |

Word/PPT 沿用 `document.render` 和 OnlyOffice；Excel 沿用版本化表格及原有预览/OnlyOffice 能力。共享 Office 会话始终只读，并先校验成果是否属于该分享。HTML 是只读呈现，不是任意可联网应用；筛选、排序、展开和视图切换由受控业务组件实现，不回写底稿。

实现入口：`frontend/src/domain/presentation.ts` 负责格式校验，`frontend/src/components/presentations/` 放独立渲染器。扩展类型时同时更新校验、渲染器、固定工具合同与 Agent 工具说明，并添加演示和测试。不要在前端按某个项目名称硬编码视图。

## 自然语言输入

工作定义可保存 `inputGuide`（最多1000字），用于描述业务用途、必要信息和一个例句。把文本输入绑定到 `request`（也兼容 user_input/requirements），已搭建的应用通过固定工作对话路由处理用户意图；询问、缺少信息和变更流程不会伪装成一次执行。已有分享不更改成员授权；私有应用首次使用只建立拥有者可用的入口。

旧工作没有自然语言输入绑定时会明确提示需要搭建连接，不会猜测或覆盖任意参数文件。已有技术组件不会因展示升级自动转换成新的业务应用。


## 功能验收与已有演示升级

已有演示使用 scripts/upgrade-business-formats-demo.py 更新工序，保留历史与共享授权。--configured-demo-model 仅对该隔离演示选择本地已配置模型，不改变全局默认模型；模型名称可在该工作的模型设置中查看。

- scripts/verify-dynamic-business-demos.py：提交两组不同自然语言输入，分别检查七种实际输出（包括解包 Word/PPT 正文），不是检查文件是否存在。
- scripts/verify-repeat-execution-ui.py：输入不变连续点击执行，确认两次独立执行成功；同一请求的网络重试保持幂等。
- scripts/verify-global-agent-input-ui.py：两处输入草稿隔离、发送按钮可用、失败保留输入、收起展开。失败分支使用受控响应，成功产物由上述真实执行验证。
- scripts/verify-business-app-ui.py：实际成果渲染、历史 Excel、展开任务视图、看板、甘特图和窄屏布局。

模型服务不可用时必须显示失败，不得伪造成功、自动换模型或以静态样例顶替结果。
