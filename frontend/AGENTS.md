# Frontend UX Principles

- Keep the platform visually quiet, minimal, and easy to scan. Avoid accumulating permanent information and toolbars.
- Place secondary actions beside existing headings or in contextual menus; do not add a full-width row for a few buttons.
- Use familiar icons with accessible names and hover tooltips for compact tools. Keep primary actions clear.
- Reveal technical details and advanced controls on demand. Preserve comfortable whitespace rather than squeezing more information into the viewport.
- Check long titles, narrow layouts, and expanded states so controls stay reachable without overlapping content.

## Studio 业务界面规范

新增业务页面、面板和卡片，以及改版的区域，都遵循此规范。公共样式位于 [foundation.css](src/styles/foundation.css)。在界面根元素加 `ux-surface`，让嵌入工作台或窄侧栏的组件也有自己的正文基准。

| 信息角色 | 用法 | 默认字号 |
| --- | --- | --- |
| 页面标题 | 语义标题加 `ux-page-title`，每页一个主标题 | 22px |
| 区域或卡片标题 | 按文档层级使用 h2 或 h3，加 `ux-section-title` | 16px |
| 正文、操作说明、字段标签、展开入口 | p、label、summary 使用公共正文样式 | 14px |
| 主次按钮、输入、选择 | 使用公共控件样式，主次用填充、描边和位置区分 | 14px |
| 时间、版本、来源等辅助信息 | 加 `ux-caption`，必要操作提示保持正文字号 | 12px |

- 字体沿用产品字体栈。优先使用上表的公共类，特殊元素引用已有的 `--font-*` 变量。调整层级时修改公共样式，避免在组件中另设字号或通过整体缩放改变密度。
- 正文和控件行高 1.5，标题行高 1.4、字重 600。页面使用已有文字、边框、表面和交互色变量。错误同时给出文字和可采取的动作。
- 卡片内边距通常 16px，相关内容间距 8px，区域间距 16px 或 24px。正文与按钮文字左侧对齐到同一内容区，主要操作使用实心按钮，次要操作靠近相关内容。文字按钮最小高度 36px。
- 保留键盘焦点样式，字段关联可见标签，展开项使用原生 details / summary。长中文标题、文件名和错误文本允许换行，按钮允许换行或换到下一行。
- 验收新增页面时，在实际父容器中检查桌面和 360px 窄屏下的标题、正文、展开入口、表单和按钮。检查计算后的字号、Tab 焦点、展开后的长文本及横向溢出。加载、禁用和错误状态沿用相同排版。
- 嵌入工作台的双栏编辑器按组件可用宽度切换并排或上下布局；侧栏展开、收起和调整宽度时都应生效。阅读区域随内容增高，长文在限定高度内滚动；编辑区为输入框保留可用高度。
