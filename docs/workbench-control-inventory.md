# 工作台页面、操作与字段清单

按源文件逐个检查，点击模块名可打开对应代码。检索控件文字或文件名可定位具体入口。

## 统计口径

- 每个 Vue 文件一行。按钮、菜单项和点击操作归入操作，输入框、选择器和勾选框归入字段，链接和折叠标题单列。
- 数字按模板定义统计。条件分支分别计数，循环模板只计一次，同名定义用 × 标数量。组件复用、运行时生成内容和第三方编辑器内部控件不重复展开。
- 标签优先取无障碍名称、静态文字、表单标签、提示和标题。动态内容仅摘录固定文字，缺少文字时标出操作与源码行号。长标签最多显示 28 字。
- 这些数字不能衡量首屏可见按钮数量或操作步数。需要结合员工角色、数据状态和实际页面走查。

基线 `ad80b99` → 当前源码。每行最后一列为三组定义的总数。

| 模块数 | 操作 | 字段 | 链接与展开 | 定义合计 |
| --- | --- | --- | --- | --- |
| 192 → 173 | 1304 → 1180 | 519 → 466 | 215 → 198 | 2038 → 1844 |

在仓库根目录运行 `node scripts/workbench-inventory.mjs --baseline ad80b99` 可重新生成。依赖来自前端工程。

## 在用页面的入口变动

配合[逐页取舍](workbench-daily-redesign.md)使用。按同一文件、同类控件和标签逐项相抵。改名、移位、条件渲染变化也会产生差异。整页退出的控件见文末。

| 模块 | 原有标签减少或换名 | 新增或调整后的标签 |
| --- | --- | --- |
| DailyDesk | **4** · 动态操作〔scene L490〕、开始另一项、离开标签页时用系统通知提醒我、查看结果 | **10** · 切换起草场景、选择〔L662〕、收起 / 预览、只改选中段落、沿用原资料再起草、返回草稿 / 开始另一项、切到其他标签页时提醒我、待查看、查看各步结果和原文、展开内容〔L788〕 |
| PersonalStart | **1** · 追加 | **2** · 追加制定计划、整理这段文字 |
| AcceptedMethod | — | **4** · 下次还要做这类工作？ / 已保存到我的流程、存为我的常用流程、整理为项目方法、不再提示 |
| ExecutionAid | **1** · 上次初稿（尚未提交） | **2** · 带入提交说明 / 带入进展草稿、上次初稿（旧依据，仅供对照） |
| HandoffPassages | — | **1** · 把这段意见带入 AI 草稿 |
| PersonalDay | — | **7** · 今天先做、核对中… / AI 帮我收尾、重试、选择〔L58〕、再看 项、收起、团队全览 |
| PersonalEvidenceField | — | **2** · 刷新版本、编辑我的原件 |
| TaskDeliveries | — | **5** · 回到最新记录、预览、切换交付记录、下载交付物、查看本次交付物 / 查看成果 |
| TaskDetailPanel | **8** · @同事 · 邀请协作 / 申请转派、查看详情〔L464〕、动态操作〔begin L562〕、整理为项目方法、求助、将建议写入摘要、查看本次交付物、下载交付物 | **4** · 上报阻塞，请求协助、选择协作人，核对后才会变更权限 / 建议接手人，提交后…、任务说明 · 字、活动记录 · 条 创建 |
| TeamBrief | — | **1** · 查看〔L306〕 |
| TeamWorkload | — | **1** · 按当前部门或项目与负责人筛选任务，并在助手中核对 / … |
| ProjectWorkbench | **4** · 已添加 / 加入阶段计划 · 已核验 %、打开我的项目、桌面助手、团队工作台 | **5** · 移除 / 加入阶段计划 · 已核验 %、我的项目、账号与隐私、退出登录、重新加载 |

## 入口和工作区（5）

| 模块 | 操作 | 字段 | 链接与展开 | 合计 |
| --- | --- | --- | --- | --- |
| [应用入口 · App](../frontend/src/App.vue) | — | — | — | 0 → 0 |
| [账号与隐私 · AccountSettings](../frontend/src/components/AccountSettings.vue) | **7** · 关闭、更新密码、生成邀请链接、重置密码、停用 / 启用、保存处理结果、刷新概况 | **7** · 当前密码、新密码、再次输入新密码、邀请账号名称、一次性账号链接、反馈处理状态、反馈处理说明 | **5** · 管理账号、用户反馈（最近 100 条）、内测运行概况 · 最近7天、最近未完成执行、资料如何使用 | 19 → 19 |
| [数据 · DataView](../frontend/src/views/DataView.vue) | **13** · 收起 / 添加连接、识别、隐藏密码 / 显示密码 ×2、正在验证连接 / 保存连接、刷新、尚未检查、检查、删除连接、开始抽取、在线查看、下载、删除数据 | **16** · 粘贴连接串，自动识别识别后会填入下方各项，请在保存前确认、连接名称、数据类型、接口地址、访问令牌或密钥（可选）、主机地址、端口、数据库名、用户名、密码、连接参数（可选）、DuckDB 文件路径、数据连接、任务名称、只读查询、文件名 | — | 29 → 29 |
| [登录 · LoginView](../frontend/src/views/LoginView.vue) | **5** · 重试、公司账号登录、收起本地登录 / 使用工作台本地账号、隐藏密码 / 显示密码、正在处理 / 设置密码并进入 | **3** · 账号、工作台本地密码 / 密码、再次输入密码 | — | 8 → 8 |
| [个人项目工作台 · ProjectWorkbench](../frontend/src/views/ProjectWorkbench.vue) | **66** · 准备个人草稿、继续上次工作、移除 / 加入阶段计划 · 已核验 %、已添加方法 / 加入相似项目方法、取消 ×4、另建个人草稿 / 创建个人草稿、账号与隐私 ×2、退出登录 ×2、当前项目正在打开 / 选择项目、新建工作流、查看〔L1190〕、正在上传文件 / 松开添加资料、动态操作〔bulkMode L1200〕、删除中… / 删除所选文件、项目导航、返回工作、我的项目、我的会议 ×3、动态操作〔inbox L1213〕、桌面助手 ×2、团队工作台、专注阅读、动态操作〔inbox L1237〕、回到团队任务 ×2、动态操作〔activeTabId L1243〕、关闭〔L1243〕、动态操作〔notice L1244〕、重新加载、用于当前工作、重试待办、关闭 ×4、上传数据文件CSV、Excel、Parquet 等结构…、上传资料文件PDF、Word、PPT、图片或文本、连接数据库连接后选择数据表或视图、接入 API通过 HTTP 服务读取业务数据、粘贴外部助手结果支持表格、CSV、JSON 或文字结论…、添加网页验证可访问后作为研究资料、隐藏密码 / 显示密码 ×2、识别、返回、正在识别 / 预览并检查、正在加入 / 确认无误，加入项目、正在验证连接 / 正在保存、关闭我的项目、新建项目、重试、还没有填写项目说明当前项目 / 打开项目、编辑项目、删除项目、个工作流、正在保存 / 保存项目、保存、正在移动 / 移动 | **30** · 来自团队工作台的问题、个人草稿内容、选择工作流、勾选〔L1200〕、选择文件〔L1201〕、名称、接口地址、访问令牌或密钥（可选）、返回格式、粘贴连接串，自动识别识别后会填入下方各项，保存前可逐项…、连接名称、数据库类型、主机地址、端口、数据库名、用户名、密码、连接参数（可选）、DuckDB 文件路径、来源名称、来自哪个助手、当时问了什么（建议填写）、粘贴原始结果、网站名称、网站地址、项目名称、项目说明、目录名称、所在分类、目标目录 | — | 95 → 96 |

## 个人今日和工作安排（15）

| 模块 | 操作 | 字段 | 链接与展开 | 合计 |
| --- | --- | --- | --- | --- |
| [今日工作 · DailyDesk](../frontend/src/components/DailyDesk.vue) | **27** · 查看〔L635〕、核对成果 / 需要处理、已读、刷新提醒、切换起草场景、选择〔L662〕、收为资料、添加资料、只保留资料、资料 · · 第 版 · 移除、取回编辑、移除资料、移除、收起 / 预览、记住偏好、忘记偏好、恢复自动、开始起草、只改选中段落、存为我的常用流程、停止起草、从断点重试、沿用原资料再起草、返回草稿 / 开始另一项、停止准备、开启桌面提醒、查看详情〔L817〕 | **14** · 本次工作内容、选择文件〔L669〕、从本项目选择资料、本次使用偏好、岗位或读者、表达与格式、避免、个人项目对话（默认模型）、私人 AI 成员协作（不含连接器和浏览器任务）、暂停在所有范围使用，保留偏好、勾选〔L725〕、独立核查并修订初稿、筛选资料覆盖、切到其他标签页时提醒我 | **14** · 待查看、资料、个人写作偏好、成果格式 · 按任务自动选择、份资料有解析提示，请先核对原件、资料覆盖 · 已整理 / · 提取时标注 · 终稿标注、资料 · 第 版 ×2、查看各步结果和原文、展开内容〔L788〕、下载引用版本的原始资料、核对原始输入与依据、资料 1 · 下载第 版、最近的起草记录 | 49 → 55 |
| [个人起步 · PersonalStart](../frontend/src/components/PersonalStart.vue) | **6** · 动态操作〔quick L162〕、追加制定计划、先添加资料 / 添加资料、整理这段文字、正在准备… / 打开场景、第 版解析失败正在解析 | **2** · 个人工作目标、选择文件〔L170〕 | — | 7 → 8 |
| [工作输入 · WorkApplicationInput](../frontend/src/components/WorkApplicationInput.vue) | **1** · 添加资料 | — | **1** · 填写说明 | 2 → 2 |
| [工作执行 · WorkExecution](../frontend/src/components/WorkExecution.vue) | **17** · 打开操作窗口、正在处理、工序与版本、设置自动调度、运行详情、正在中止 / 中止、正在检查并启动 / 正在恢复、刷新 ×2、恢复默认、动态操作〔handleNextAction L384〕、已确认办理成功、已确认未办理、重试、取消本轮、查看本轮实现版本、查看步骤执行记录 | **2** · 请先到业务网站核对 这次操作，再填写核对依据、执行记录 | **15** · 待处理 轮提交、查看未通过项、浏览器技术产物 · 已保存 / 待整理、下载固定浏览器脚本、固定 SQL / 固定工具调用、实现校验值与模型配置、已归档技术资源、实现清单 · 资源版本、展开内容〔L421〕、执行说明、下载执行记录、Agent 设计过程、展开内容〔L433〕、全局工序与产物版本、执行结果与来源记录 | 34 → 34 |
| [工作结果 · WorkResults](../frontend/src/components/WorkResults.vue) | **5** · 向 Agent 提问或提出修改、展开成果、重新加载、返回当前成果、与 Agent 对话 | **2** · 选择成果、成果历史 | **2** · 下载成果、下载该版本 | 9 → 9 |
| [周期安排 · WorkScheduleDialog](../frontend/src/components/WorkScheduleDialog.vue) | **5** · 关闭调度、暂停调度、关闭、保存中… / 保存并启用、刷新调度记录 | **7** · 执行方式、间隔（分钟）、执行时间、周、执行日期和时间、Cron 表达式秒、分、时、日、月、星期，秒固定为 0、时区 | — | 12 → 12 |
| [分享工作 · WorkShareDialog](../frontend/src/components/WorkShareDialog.vue) | **6** · 关闭分享窗口、添加成员、移除成员、复制链接、关闭、保存中… / 保存分享 | **2** · 成员账号、使用权限 | — | 8 → 8 |
| [工作流设置 · WorkflowSettings](../frontend/src/components/WorkflowSettings.vue) | **3** · 关闭、应用到本轮、确认保存新版本 / 恢复此版本 | **4** · 选择项〔L110〕、工作流版本、执行步骤、处理要求 | **2** · 对照当前版本的处理要求、查看技术定义 | 9 → 9 |
| [我的决策 · InboxDecision](../frontend/src/teamops/InboxDecision.vue) | **1** · 重试 | — | — | 1 → 1 |
| [我的日程 · PersonalAgenda](../frontend/src/teamops/PersonalAgenda.vue) | **3** · 今天、刷新、桌面助手 | **1** · 日期 | — | 4 → 4 |
| [个人答复 · PersonalAnswer](../frontend/src/teamops/PersonalAnswer.vue) | **3** · 关闭、跳转〔L154〕、打开全部待办和待决策事项 | **1** · 工作所属团队 | **2** · 打开团队工作台、查看本期引用（） | 6 → 6 |
| [个人今日 · PersonalDay](../frontend/src/teamops/PersonalDay.vue) | **13** · 今天先做、核对中… / AI 帮我收尾、显示详情 / 隐藏详情、全部待办、重试、选择〔L58〕、已逾期 / 截止%、更新进展、AI 帮我准备、反馈困难、再看 项、收起、团队全览 | — | — | 6 → 13 |
| [交付凭证 · PersonalEvidenceField](../frontend/src/teamops/PersonalEvidenceField.vue) | **4** · 加载更多、刷新、刷新版本、编辑我的原件 | **2** · 个人成果版本、确认共享此版本 | — | 4 → 6 |
| [团队待办 · PersonalInbox](../frontend/src/teamops/PersonalInbox.vue) | **13** · 我发起的 / 邀请我 · 第 版进入协同 / 核对保存…、刷新协同文档、搜索待办、清除、刷新、选择〔L489〕、收起 / 更多筛选、建议先看 · · 决策期限、查看全部待办、查看全部任务、建议先看 ·阶段待核验· %已逾期 · 截止、重试、下一项 | **1** · 待办关键词 | **1** · 如何用个人 Agent 完成团队任务？ | 15 → 15 |
| [自动草稿 · TeamAutoDrafts](../frontend/src/teamops/TeamAutoDrafts.vue) | **7** · 刷新记录、管理 AI 成员 / 添加 AI 成员、暂停自动准备 / 移除旧授权、重新授权 / 开启自动准备、确认授权此项目、取消、触发操作〔L93〕 | **1** · 筛选自动准备项目 | **1** · 认领后自动准备草稿· 已开启 / 个项目 | 9 → 9 |

## 对话和 AI 成员（27）

| 模块 | 操作 | 字段 | 链接与展开 | 合计 |
| --- | --- | --- | --- | --- |
| [对话输入 · AgentComposer](../frontend/src/components/AgentComposer.vue) | **2** · 中止执行、发送 | **1** · 向 Agent 发送消息 | — | 3 → 3 |
| [个人对话 · AgentConversation](../frontend/src/components/AgentConversation.vue) | **1** · 新消息 | — | — | 1 → 1 |
| [AI · AgentCrewDesk](../frontend/src/components/AgentCrewDesk.vue) | **25** · 协作记录、新协作 ×2、关闭协作、更换成员、已重新核对摘录、恢复默认任务要求、替换为当前个人草稿、重新读取依据、补充要求、查看详情〔L553〕、刷新记录、复制结果、开始协作、停止协作、取消 ×2、确认提交验收、确认继续、确认删除、删除记录、从失败处继续、提交验收、选用全部 / 份成果、追加到个人草稿 | **3** · 用一句话补充要求。拿不准时，先向交办人确认。 / 写下…、用工具完成、带上项目依据 | **8** · 核对 条脱敏依据 · 开始后交给模型、查看原任务、核对工单要求 / 核对团队任务要求、核对项目统计、核对同名列差额、资料 · 第 版、核对授权资料摘要和统计、展开内容〔L621〕 | 36 → 36 |
| [AI · AgentCrewEditor](../frontend/src/components/AgentCrewEditor.vue) | **17** · 关闭成员设置、使用推荐成员、授权 本次直接准备成果、自定义成员、编辑 / 取消选择、编辑、添加、删除成员、继续编辑、确认删除 / 放弃修改、返回、正在处理… / 保存成员、重试 ×2、完成、取消委派 / 使用普通助手、使用所选成员 | **7** · 查找成员、成员名称、职责、限制手动委派的主题查询工具、勾选〔L243〕、预期交付（选填）、验收标准（选填） | — | 24 → 24 |
| [对话消息 · AgentMessage](../frontend/src/components/AgentMessage.vue) | — | — | — | 0 → 0 |
| [任务执行概览 · AgentWorkOverview](../frontend/src/components/AgentWorkOverview.vue) | **14** · 重命名工作、原始要求、分享工作流、修改要求 / 打开对话、补充说明、补充输入、展开阅读、查看当前版本、核对新版并更新工序、同步资料、触发操作〔L213〕、查看、第 版、上传新资料到项目 | **1** · 工序产物 | **8** · 工作进展/、查看引用的第 版、辅助材料、工序摘要、查看详细记录、参考资料、从项目资料选择、技术执行记录 · 浏览器 | 23 → 23 |
| [模型设置 · AssistantModelSettings](../frontend/src/components/AssistantModelSettings.vue) | **5** · 读取设置、关闭运行设置、AI 成员、协作记录、保存中… / 保存 | **3** · 跟随工作台、Codex CLI、OpenCode CLI | — | 8 → 8 |
| [个人助手 · AssistantPanel](../frontend/src/components/AssistantPanel.vue) | **16** · 打开 AI 助手、自动执行、逐步确认、收起助手、新建工作流、查看产物、查看本轮成果、我的待办、动态操作〔assistant L393〕、梳理项目资料、生成资料摘要、业务知识建模、收起较早对话、工作过程 条进展、撤销本次操作、确认中… / 允许访问 | **2** · 历史对话、记住相同目标与范围，30天内有效，修改内容须重新确认 | **6** · 更多提问示例、查看当时计划、技术详情、错误详情、问题详情、本次确认范围 | 24 → 24 |
| [回答排版 · AssistantRichText](../frontend/src/components/AssistantRichText.vue) | — | — | — | 0 → 0 |
| [交付文件 · CrewArtifactList](../frontend/src/components/CrewArtifactList.vue) | **1** · 收起 / 预览 | — | **2** · 下载全部、下载 | 3 → 3 |
| [浏览器授权 · CrewBrowserPermission](../frontend/src/components/CrewBrowserPermission.vue) | **4** · 使用当前系统列表、本次跳过、重新检测、改为指定网页 | **1** · 按目标选择常用系统 | **1** · 常用系统与技能 · 请完成或取消编辑 | 6 → 6 |
| [交付自检 · CrewDeliveryCheck](../frontend/src/components/CrewDeliveryCheck.vue) | **2** · 正在保存… / 已逐份核对，保存记录、补正要求并重做 | **1** · 核验依据与结论（仅本人可见） | **1** · 已核验本版全部文件 · 查看本人记录 | 4 → 4 |
| [任务资料 · CrewGoalSources](../frontend/src/components/CrewGoalSources.vue) | **2** · 重试、返回选择来源 / 管理工作台授权 | **5** · 按主题查询 WeTask、邮件或会议纪要、所属组织、WeTask 工单· 会议纪要、查询主题、允许以本人身份查询一次，向站点模型提供脱敏摘录。主题和… | — | 7 → 7 |
| [项目工具 · CrewProjectTool](../frontend/src/components/CrewProjectTool.vue) | **1** · 重试 | **2** · 选择团队项目、授权项目统计 | **1** · 项目统计 · ·使用团队项目统计（可选） | 4 → 4 |
| [常用系统 · CrewSystemLibrary](../frontend/src/components/CrewSystemLibrary.vue) | **9** · 正在保存… / 保存并授权、取消 ×2、正在处理… / 确认移除、添加常用系统、刷新列表、编辑 / 重新授权、移除、忘记 | **5** · 系统类型、系统名称、什么时候用、入口网址、勾选〔L92〕 | **1** · 已学技能 | 15 → 15 |
| [执行选项 · CrewWorkOptions](../frontend/src/components/CrewWorkOptions.vue) | **2** · 移除资料、重新读取 | **2** · 添加对照资料 / 选择授权资料、自动提交验收 | — | 4 → 4 |
| [执行回执 · ExecutionReceipt](../frontend/src/components/ExecutionReceipt.vue) | **4** · 登记已核对的结果、反馈问题、取消、正在保存 / 保存记录 | **3** · 查看执行记录、实际核验结论、本次实际凭据（时间、记录、数据等） / 遇到了什么问题… | **2** · 执行记录与反馈、历史记录 | 9 → 9 |
| [执行进度 · ProgressSteps](../frontend/src/components/ProgressSteps.vue) | **1** · 当前查看 | — | — | 1 → 1 |
| [用量 · RunTokenUsage](../frontend/src/components/RunTokenUsage.vue) | — | — | **1** · 本轮已知用量 · tokens· 最近增加 | 1 → 1 |
| [团队对话 · AgentConversation](../frontend/src/teamops/AgentConversation.vue) | **11** · 收起授权 / 管理授权、新对话、触发操作〔L226〕、动态操作〔standards L229〕、按我的原话交办、核对 AI 草稿、转到个人 Agent 处理 ×2、停止、重试、仅直接查询 | **1** · 全部成功后继续处理原目标，后续写入仍需确认 | **3** · 查看依据、打开链接〔L230〕、查看已确认的内容 | 15 → 15 |
| [外部操作确认 · AgentExternal](../frontend/src/teamops/AgentExternal.vue) | **3** · 核对回执、正在提交… / 确认、跳过 | **5** · 收件邮箱、发送目标、标题、实际进度（%）、正文 / 说明 | — | 8 → 8 |
| [授权范围 · AgentPermissions](../frontend/src/teamops/AgentPermissions.vue) | **3** · 重新读取、允许并继续 / 保存授权、撤销全部授权 | **3** · 范围已变化，请重新选择、原 WeLink 设备（暂不可用，可取消）、记住我的选择 | — | 6 → 6 |
| [操作回执 · AgentReceipts](../frontend/src/teamops/AgentReceipts.vue) | **7** · 操作回执、刷新、保留、确认取消、取消排队、上一页、下一页 | — | — | 7 → 7 |
| [团队回答 · AgentRichReply](../frontend/src/teamops/AgentRichReply.vue) | **2** · 复制回答、核对当前权限与进展… / 收起报告 | **1** · 回答正文 | — | 3 → 3 |
| [任务提案 · AgentTaskProposal](../frontend/src/teamops/AgentTaskProposal.vue) | **3** · 触发操作〔L62〕、正在核对并提交… / 确认、跳过 | **7** · 实际进度（%）、下调原因（仅负责人可调整）、阻塞原因、发给负责人的协调意见 / 本次完成情况、下一步（选填）、成果链接、无需链接的原因（也可打开任务添加附件） | — | 10 → 10 |
| [交给AI成员 · CrewHandoff](../frontend/src/teamops/CrewHandoff.vue) | **3** · 取消委派 / 交给 AI 成员制作成果、查看本次协作、新建个人对话并选人 / 创建个人协作成果项目和对话并选人 | **2** · 同时带入我的上一条问题、保存到个人项目 | — | 5 → 5 |
| [提示词库 · PromptLibrary](../frontend/src/teamops/PromptLibrary.vue) | **21** · 项目标准流程 / 常用流程、保存到我的流程、取消 ×2、确认、刷新、查看全部、保存当前目标 / 新建个人流程、项待我审核、查找、用作草稿 ×2、编辑、提交共享、删除、存为个人副本、审核发布、退回修改、撤回、上一页、下一页 | **9** · 名称、流程内容、接收项目、输入项〔L182〕、退回原因、组织、查看、项目、查找流程 | **2** · 查看步骤、查看步骤与版本信息 | 32 → 32 |

## 团队首页和组织（20）

| 模块 | 操作 | 字段 | 链接与展开 | 合计 |
| --- | --- | --- | --- | --- |
| [账号邀请 · AccountInvitations](../frontend/src/teamops/AccountInvitations.vue) | **7** · 复制 / 的邀请链接、管理已有账号、正在核对 / 核对名单、返回修改、确认生成 条链接、停止后续邀请、清空并关闭 | **2** · 新账号名单、已核对名单，知悉这些账号之前尚未使用的邀请链接会立即失效 | — | 9 → 9 |
| [成员编辑 · DirectoryEditor](../frontend/src/teamops/DirectoryEditor.vue) | **2** · 取消、动态操作〔L58〕 | — | — | 2 → 2 |
| [工号添加 · EmployeeEnrollment](../frontend/src/teamops/EmployeeEnrollment.vue) | **3** · 返回修改、取消、处理中… / 确认加入 | **2** · 加入范围、员工工号 | — | 5 → 5 |
| [成效明细 · ImpactPages](../frontend/src/teamops/ImpactPages.vue) | **3** · 重试、上一页、下一页 | — | — | 3 → 3 |
| [协作成效 · ImpactPanel](../frontend/src/teamops/ImpactPanel.vue) | **4** · AI 成效、刷新、收起退回任务 / 查看退回任务、查看流程与版本 | — | **1** · 打开链接〔L69〕 | 5 → 5 |
| [样本 · ImpactSample](../frontend/src/teamops/ImpactSample.vue) | **6** · 收起反馈 / 这次用 AI 省时了吗？、重新读取、保留、确认撤回、保存反馈、撤回记录 | **4** · AI 参与的流程、同类工作纯人工用时（分钟）、本次人工用时（分钟，含核对、返工）、对 AI 初稿做了多少修改 | — | 10 → 10 |
| [组织记录 · OrgHistory](../frontend/src/teamops/OrgHistory.vue) | **4** · 变更历史、查看最新、重试、查看更早版本 | **3** · 记录类型、查询对象、截至 | **1** · 项目成员 人 | 8 → 8 |
| [快速查找 · QuickFind](../frontend/src/teamops/QuickFind.vue) | **3** · 跳转〔L54〕、显示更多、返回查找 | **1** · 搜索可管理的项目 / 查找团队工作 | — | 4 → 4 |
| [人员安排 · StaffingPanel](../frontend/src/teamops/StaffingPanel.vue) | **7** · 我的忙闲与代理、休假 / 忙碌、接下来 2 小时、24 小时、重新读取、取消安排并撤销代理、保存并授权 / 保存安排 | **5** · 开始时间、结束时间、委托他人代理验收、授权范围、代理人 | — | 12 → 12 |
| [团队助手 · TeamBrief](../frontend/src/teamops/TeamBrief.vue) | **19** · 清空输入、查看〔L306〕、打开、核对会议操作、生成任务草稿 / 查询、提交〔L325〕、执行〔L333〕、绑定例会并开启会后自动处理、关闭回答、交给 Agent 分析、触发操作〔L366〕、复制简报、转到个人 Agent 处理、查我的 WeTask 项目、查看我的工作台项目、管理项目连接、查看待决策事项、查看我的待处理决策、查看明细 | **3** · 工作助手模式、描述任务安排 / 查询团队进展、简报与引用链接 | **1** · 查看引用任务（） | 22 → 23 |
| [团队治理 · TeamGovernance](../frontend/src/teamops/TeamGovernance.vue) | **12** · Agent 权限与审计收起 / 查看、调用策略、操作记录、刷新、查看调用记录、保存策略、查询、清空筛选、导出 JSON、查看详情〔L228〕、上一页、下一页 | **12** · 管理能力、允许后续调用、全组织每日次数，0 表示不限、输入单价、输出单价、类型、操作人、结果、开始日期、结束日期、操作或工具、对象编号 | **2** · 费用估算 · 人民币元 / 百万 Token、日期和操作编号 | 26 → 26 |
| [通知 · TeamNotices](../frontend/src/teamops/TeamNotices.vue) | **4** · 通知、全部标为已读、重试、自动督办 | — | — | 4 → 4 |
| [组织与成员 · TeamOrganization](../frontend/src/teamops/TeamOrganization.vue) | **15** · 新增部门、动态操作〔selected L188〕、展开 / 收起、动态操作〔selected L196〕、编辑部门或团队、查看任务、邀请账号、批量添加 ×2、添加成员、的任务、编辑、上一页、下一页、按工号添加 | **16** · 查找部门或团队、查找成员、筛选角色、名称、类型、上级、系统账号、系统账号 暂无可选账号，请先邀请对方完成注册、姓名、主部门、角色、岗位、汇报给、兼任部门与团队、技能、系统账号已停用 / 允许访问此组织 | — | 31 → 31 |
| [翻页 · TeamPager](../frontend/src/teamops/TeamPager.vue) | **2** · 上一页、下一页 | — | — | 2 → 2 |
| [成员名单 · TeamRosterDialog](../frontend/src/teamops/TeamRosterDialog.vue) | **4** · 定位第 行、返回修改、取消、正在添加… / 正在核对… | **2** · 默认部门、成员名单 | **2** · 从表格复制多列、已跳过 行 | 8 → 8 |
| [团队导航 · TeamSpace](../frontend/src/teamops/TeamSpace.vue) | **9** · 重试、重新读取组织、切换页面〔L360〕、快速查找、桌面助手、切换页面〔L383〕、刷新团队数据、从 WeLink 导入、新建任务 | — | — | 9 → 9 |
| [团队起步 · TeamStart](../frontend/src/teamops/TeamStart.vue) | **5** · 添加成员、粘贴名单、邀请新账号、交办第一项任务、从会议提取 | — | — | 5 → 5 |
| [团队入口 · TeamWorkbench](../frontend/src/teamops/TeamWorkbench.vue) | **11** · 切换组织、动态操作〔L150〕、组织与成员、新建组织 ×2、账号与隐私、退出登录、重新加载、刷新成员资格、取消、创建组织 | **1** · 组织名称 | **1** · 个人工作台● | 13 → 13 |
| [团队分工 · TeamWorkload](../frontend/src/teamops/TeamWorkload.vue) | **15** · AI 参与待验收、项目周报 / 部门周报、展开团队分工 / 收起团队分工、重新读取、动态操作〔byMetric L252〕、在手 · 待验需交接暂不可用项求助项逾期项阻塞项临期项…、精简显示 / 展开名单 · 人次、返回团队、按当前部门或项目与负责人筛选任务，并在助手中核对 / …、安排新任务、重试、查看在手任务、%AI 参与 ·截止、改派、验收成果 / 查看详情 | **4** · 分工统计范围、查找分工成员、成员排序、筛选跟进事项 | **1** · 工作量说明 · 统计 | 19 → 20 |
| [今日重点 · TodayPanel](../frontend/src/teamops/TodayPanel.vue) | **34** · 触发操作〔L189〕、待处理决策、决策记录 ×2、新变化 / 跟踪变化、收起 / 查看简报、跟进〔L196〕、日程未同步，重试、需协调 （部分）、我交办的未结任务、交办有风险、待确认纪要 ×2、共 封待核对、方法审核未同步，重试、触发操作〔L218〕、从本周验收整理经验、优先跟进、需协调、重试 ×2、我、我能认领或推进的任务、决策期限、查看全部待处理决策、触发操作〔L255〕、已到期，待补报 / 待填报 · 项目管理者 · 截止、查看项目目标、跟进〔L267〕、触发操作〔L272〕、进入会议、关闭并刷新、系统、已回顾全部 / 项，继续跟踪 | — | — | 34 → 34 |

## 项目、任务和决策（33）

| 模块 | 操作 | 字段 | 链接与展开 | 合计 |
| --- | --- | --- | --- | --- |
| [负责人 · AssigneeField](../frontend/src/teamops/AssigneeField.vue) | **2** · 动态操作〔value L75〕、在办 | **1** · 负责人 | — | 3 → 3 |
| [决策操作 · DecisionActionDialog](../frontend/src/teamops/DecisionActionDialog.vue) | **4** · 重新读取可选成员、取消、查看最新内容、处理中… / 确认 | **4** · 方案、执行人、决策者、处理说明 | — | 8 → 8 |
| [决策中心 · DecisionCenter](../frontend/src/teamops/DecisionCenter.vue) | **7** · 动态操作〔filter L126〕、发起决策、查看全部任务、重试 ×2、执行 · 决策、决策列表 | **1** · 搜索决策 | — | 8 → 8 |
| [发起决策 · DecisionComposer](../frontend/src/teamops/DecisionComposer.vue) | **9** · 重新读取、让 Agent 拟方案、添加方案、放弃草案 / 收起、替换方案和建议 / 应用草案、正在拟方案… / 确认生成、移除方案、取消、提交中… / 提交决策 | **7** · 关联任务、决策问题、决策者、决策期限、方案、影响、建议 | — | 16 → 16 |
| [决策记录 · DecisionRecord](../frontend/src/teamops/DecisionRecord.vue) | **2** · 原任务、动态操作〔action L53〕 | — | **1** · 决策历史 | 3 → 3 |
| [依赖风险 · DeliveryRisks](../frontend/src/teamops/DeliveryRisks.vue) | **5** · 请 AI 分析优先顺序、重试、跟进〔L61〕、前置、最早受影响 | — | **1** · 交付要协调 ·· ，影响 项 | 6 → 6 |
| [AI · ExecutionAid](../frontend/src/teamops/ExecutionAid.vue) | **5** · 更新核对、带入提交说明 / 带入进展草稿、已复制 / 复制初稿、允许模型核对并起草、重新核对 | **2** · 成果初稿（仅本人当前可见）、上次初稿（旧依据，仅供对照） | **1** · 核对依据与起草成果 | 7 → 8 |
| [执行计划 · ExecutionPlan](../frontend/src/teamops/ExecutionPlan.vue) | **11** · 分工与跟踪 / 定目标、安排工作、执行跟踪、上一页、下一页、正在规划… / 生成分工、已选用 / 按此方法重新生成、移除第 / 项、补充一项、返回目标、确认派发 项 | **9** · 希望达成什么结果？、目标截止时间、允许已配置的模型根据去标识的目标和选用的方法建议分工、谁来验收这组工作？交付后进入验收人的个人待办，你仍可跟…、任务名称、负责人、截止时间、验收标准、第 项 | **3** · .· · 截止自报 % · 核验、复盘并保存为项目方法、参考项目方法 | 23 → 23 |
| [交接 · HandoffPassages](../frontend/src/teamops/HandoffPassages.vue) | **3** · 把这段意见带入 AI 草稿、加入草稿（）、清除选择 | **2** · 查找任务段落、勾选〔L53〕 | **1** · 引用交接记录让 AI 跟进 / 引用任务记录 · 段可选 | 5 → 6 |
| [目标编辑 · ObjectiveEditor](../frontend/src/teamops/ObjectiveEditor.vue) | **2** · 返回列表 / 取消、正在保存… | **10** · 实际值（）、数据时间、数据依据、目标名称、数据来源、计量单位、基线值、累计目标（项） / 目标值、目标日期、数据填报人 | — | 12 → 12 |
| [目标历史 · ObjectiveHistory](../frontend/src/teamops/ObjectiveHistory.vue) | **1** · 重试 | — | **1** · 依据与历史 | 2 → 2 |
| [目标 · ObjectivePanel](../frontend/src/teamops/ObjectivePanel.vue) | **8** · 重新读取、刷新目标、新增目标、当前目标、已归档、调整目标、恢复目标 · / 归档目标、更新实际值 | — | **1** · 进展与偏差如何计算？ | 9 → 9 |
| [项目答复 · ProjectAnswer](../frontend/src/teamops/ProjectAnswer.vue) | **3** · 显示更多 WeTask 项目、重新查询、显示更多工作台项目 | **1** · 筛选项目名称或编号 | **2** · 打开 WeTask 授权页 / 打开 WeTask、已连接 WeTask / 查看项目 › | 6 → 6 |
| [项目自动化 · ProjectAutomation](../frontend/src/teamops/ProjectAutomation.vue) | **2** · 重新读取、切换〔L66〕 | — | — | 2 → 2 |
| [项目连接 · ProjectConnections](../frontend/src/teamops/ProjectConnections.vue) | **7** · 会前简报、整理会议、重试 ×3、管理沟通群 / 关联 WeLink 群、会后自动派单 | — | **1** · 尚未开通 | 8 → 8 |
| [项目群 · ProjectGroups](../frontend/src/teamops/ProjectGroups.vue) | **7** · 解除关联、取消、确认解除、复制、刷新关联、生成配对码、关闭 | **2** · 群备注、群配对码 | — | 9 → 9 |
| [项目工单 · ProjectWeTask](../frontend/src/teamops/ProjectWeTask.vue) | **6** · 更换项目 / 选择 WeTask 项目、重新读取、查看项目任务、取消、正在保存… / 确认解除、解除 WeTask 绑定 | **1** · 选择 WeTask 项目 | — | 7 → 7 |
| [简报依据 · PublicationFacts](../frontend/src/teamops/PublicationFacts.vue) | — | **1** · 引用 | **1** · 查看来源 | 2 → 2 |
| [范围 · ScopeFields](../frontend/src/teamops/ScopeFields.vue) | — | **2** · 归属组织、关联项目 | — | 2 → 2 |
| [阶段凭证 · StageEvidence](../frontend/src/teamops/StageEvidence.vue) | — | — | **2** · 打开链接〔L15〕、查看成果链接 | 2 → 2 |
| [阶段执行 · StagePanel](../frontend/src/teamops/StagePanel.vue) | **13** · 刷新阶段计划、移除阶段、添加阶段、平均分配、确认并锁定计划、恢复建议、选择证据申请核验、提交核验、取消 ×2、核验通过、退回修改、确认退回 | **4** · 阶段、权重 (%)、已有工作证据、退回原因 | **4** · 阶段计划 · 查看建议并调整 / 已核验 · 项待核验、展开内容〔L173〕、计划与核验记录、查看当时的证据 | 21 → 21 |
| [进展分布 · TaskBreakdown](../frontend/src/teamops/TaskBreakdown.vue) | **3** · 动态操作〔dimension L38〕、已验收 /、有 / 项风险任务 | — | — | 3 → 3 |
| [任务列表 · TaskCollection](../frontend/src/teamops/TaskCollection.vue) | **2** · 截止%、反馈困难 | — | — | 2 → 2 |
| [交办 · TaskComposer](../frontend/src/teamops/TaskComposer.vue) | **7** · 第 / 项、动态操作〔form L278〕、改为手动重填 / 手动填写、整理中… / 继续核对、返回输入、保存草稿、核对并派发 / 创建待分派任务 | **13** · 一句话安排任务，也可分行填写多项、允许使用组织配置的模型提取任务、任务名称、验收人、截止时间、优先级、验收标准、任务说明、计划开始时间、任务来源、来源编号手工登记，保存后不可修改。仅向有权查看任务的人…、协作人、前置任务 | **1** · 说明、开始时间、来源、协作人与前置任务· 已填写 | 21 → 21 |
| [任务委派 · TaskDelegation](../frontend/src/teamops/TaskDelegation.vue) | **5** · 查看 AI 成员委派结果、从待处理移除、委派 AI 成员、AI 成员委派记录、刷新委派状态 | — | — | 5 → 5 |
| [交付记录 · TaskDeliveries](../frontend/src/teamops/TaskDeliveries.vue) | **2** · 回到最新记录、预览 | **1** · 切换交付记录 | **2** · 下载交付物、查看本次交付物 / 查看成果 | 0 → 5 |
| [任务详情 · TaskDetailPanel](../frontend/src/teamops/TaskDetailPanel.vue) | **28** · 重试、父任务、前置任务、触发操作〔L492〕、受邀成员可查看完整记录、核对 v ×2、重新读取任务服务、查看详情〔L558〕、上报阻塞，请求协助、更多操作、拆分子任务、动态操作〔L585〕、选择协作人，核对后才会变更权限 / 建议接手人，提交后…、交给个人 Agent、关联决策 / 发起或查看决策、求助、返回、保留文字并核对新版、查看最新版本、动态操作〔editedProgress L722〕、采用说明中的进度 ×2、保留当前 %、改用成果链接 / 选择个人成果、同步中… / 核对交接、返回任务要点 / 返回交接摘要、展开更早记录 | **14** · 交接后的验收人、保留或添加协作人、申请延期至、遇到什么困难，需要谁协助？ / 原因、建议接手人、交接摘要、进展说明 / 提交说明、人工进度（%）、下调原因、预计完成时间（可选）、下一步（可选）、成果链接（可选）、成果链接、无需交付物时请说明原因 | **11** · 任务说明 · 字、子任务 · （显示前 100 项）、会议依据 · 发言人未标注、交接摘要 · · v、申请人交接摘要 · v、在个人工作台处理、补充时间或下一步 / 补充时间、下一步或成果链接、活动记录 · 条 创建、当时的安排、下载交付物、查看成果 | 57 → 53 |
| [任务浏览 · TaskExplorer](../frontend/src/teamops/TaskExplorer.vue) | **13** · 重试、项待验收、进展分布、统计口径、收起筛选 / 搜索与筛选、动态操作〔layout L202〕、重置、项需要我处理、项、添加成员、管理项目、记录会议、查看全部任务 | **5** · 按任务状态筛选、筛选部门、筛选项目、筛选负责人、搜索任务 | — | 18 → 18 |
| [工作方法 · TaskGuide](../frontend/src/teamops/TaskGuide.vue) | **2** · 重新读取方法、清空勾选 | **2** · 可参考的方法、勾选〔L133〕 | **1** · 任务原用方法 / 相似任务做法 · · 第 版 （已勾… | 5 → 5 |
| [任务快照 · TaskSnapshot](../frontend/src/teamops/TaskSnapshot.vue) | **1** · 待分派· %截止 / 更新 | — | — | 1 → 1 |
| [团队项目 · TeamProjects](../frontend/src/teamops/TeamProjects.vue) | **27** · 动态操作〔mode L262〕、显示全部项目、从 WeTask 接入 ×2、新建 WeTask 项目 / 新建项目、刷新、触发操作〔L299〕、量化目标 ×2、项目连接 ×2、更多时间节点、触发操作〔L316〕、仅解除工作台关联、查看任务、重新接入原项目、安排任务、编辑、刷新 WeTask、删除 WeTask 项目、更多项目、重新读取、由部门负责人 负责、选入本部门其余 人、设置计划、里程碑和验收说明（可选）、移除里程碑、添加里程碑 | **21** · 查找项目、项目状态 ×2、我的 WeTask 项目、项目名称、归属部门、项目负责人、项目成员、项目目标、项目类型、优先级、参与部门、项目描述、项目验收说明、风险与应对、计划进度（%）、计划启动、计划结束、里程碑、截止时间、完成 | **2** · 项目详情 · / 里程碑、项目类型、参与部门与验收说明（可选） | 50 → 50 |
| [团队简报 · TeamPublications](../frontend/src/teamops/TeamPublications.vue) | **12** · 综合简报 待审 / 未读!、选择〔L232〕、汇总、取消本页 / 选本页、清空、核对并送审、返回选取、提交审核、返回列表、标为已读、保存〔L311〕、未读综合简报 | **5** · 统计区间、项目范围、简报检索词、审核人、收件人 | **1** · 按日验收（） | 18 → 18 |
| [工作报告 · WorkReportCard](../frontend/src/teamops/WorkReportCard.vue) | **4** · 复制简报、下载简报、核对原任务、收起 / 再看 | **1** · 简报与引用链接 | **1** · 统计口径 | 6 → 6 |

## 会议和日程（13）

| 模块 | 操作 | 字段 | 链接与展开 | 合计 |
| --- | --- | --- | --- | --- |
| [日历绑定 · CalendarBindingDialog](../frontend/src/teamops/CalendarBindingDialog.vue) | **4** · 解除关联、取消、刷新日程、保存中… / 确认解除 | **3** · 仅本次、整个周期、日程关联项目 | — | 7 → 7 |
| [会议日程 · MeetingAgenda](../frontend/src/teamops/MeetingAgenda.vue) | **8** · 重试、收起 / 展开所有草稿、打开 WeLink 草稿、第 版、本版不再提醒、收起 / 展开所有日程、关联项目、会前简报 | — | **1** · 纪要邮件 | 9 → 9 |
| [会议答复 · MeetingAnswer](../frontend/src/teamops/MeetingAnswer.vue) | **3** · 打开会议、查 的本机会议、桌面助手 | — | — | 3 → 3 |
| [提取纪要 · MeetingCapture](../frontend/src/teamops/MeetingCapture.vue) | **3** · 上传文件、移除文件、上传并后台转写 / 生成纪要草稿 | **8** · 选择会议文件、会议原文、已向参会人说明录制、转写和组织留存政策，并获得同意、会议主题、会议时间、参会人、会议议程、允许使用组织配置的模型整理内容 | **1** · 补充议程 | 12 → 12 |
| [批量草稿 · MeetingDraftBatch](../frontend/src/teamops/MeetingDraftBatch.vue) | **2** · 关闭、已保存 / 项 | **1** · 已保存 | — | 3 → 3 |
| [会议操作 · MeetingOperation](../frontend/src/teamops/MeetingOperation.vue) | **8** · 动态操作〔decide L154〕、重新核对、打开桌面助手、查看已有绑定、刷新会议列表 / 查询本机会议、取消、关闭 ×2 | **7** · 项目、执行电脑、会议日期、会议、绑定范围、允许组织模型整理纪要、自动派发已核验的明确交办 | — | 15 → 15 |
| [会前准备 · MeetingPrep](../frontend/src/teamops/MeetingPrep.vue) | **9** · 重试 ×2、刷新简报、建议议程、任务明细、截止 ×2、收起 / 再看、动态操作〔filter L128〕 | — | — | 9 → 9 |
| [会议记录 · MeetingRecord](../frontend/src/teamops/MeetingRecord.vue) | **20** · 接手会议、保存、核对并移除、更正纪要 / 编辑纪要、确认并发布、第 / 项，查看原文第、批量保存草稿、发言、查看原文、取消关联、触发操作〔L309〕、关联原任务、查看任务 ×2、另建任务 / 转为任务、动态操作〔seek L333〕、从此段创建任务、显示更多片段、取消、发布更正 / 确认并发布 | **4** · 纪要版本、会议协管人、搜索原文、每行一条 | **3** · 参会人 位、设置会议协管、会议原文 · 段 | 27 → 27 |
| [会议规则 · MeetingRuleDialog](../frontend/src/teamops/MeetingRuleDialog.vue) | **3** · 取消、重新读取、保存中… / 确认启用 | **3** · 启用会后自动派单、默认期限（自然日）、默认验收标准 | — | 6 → 6 |
| [发言人 · MeetingSpeakers](../frontend/src/teamops/MeetingSpeakers.vue) | **4** · 重新读取、确认授权并负责验收、撤销、提交提名 | **3** · 主持人、可派单的参会人、从提名日起有效天数（1 至 90 天） | **1** · 授权其他参会人派单 | 8 → 8 |
| [会议列表 · MeetingsPanel](../frontend/src/teamops/MeetingsPanel.vue) | **7** · 重试 ×2、会后自动派单、整理会议、重新读取会议服务、已发布 / 草稿、会议列表 | — | — | 7 → 7 |
| [项目日历 · ProjectCalendar](../frontend/src/teamops/ProjectCalendar.vue) | **12** · 选择日程、刷新日程、解除关联、取消、确认解除、上一页 ×2、下一页 ×2、搜索、重新读取、关联整个周期 / 关联本次 | **1** · 日程标题 | — | 13 → 13 |
| [录音队列 · RecordingQueue](../frontend/src/teamops/RecordingQueue.vue) | **6** · 保留、确认删除、立即继续、取消转写、关闭、重试 | — | — | 6 → 6 |

## 桌面助手和外部服务（35）

| 模块 | 操作 | 字段 | 链接与展开 | 合计 |
| --- | --- | --- | --- | --- |
| [浏览器任务 · BrowserAgentTasks](../frontend/src/components/BrowserAgentTasks.vue) | **5** · 动态操作〔control L75〕、暂停并接管、查看实时浏览器、打开操作窗口、重试 | — | **4** · 执行记录已保留 · 尚未发布脚本 / 人工协助恢复成功…、查看执行记录与交付凭据 / 查看待校验草稿、打开链接〔L74〕、查看详细记录 | 9 → 9 |
| [重要操作确认 · BrowserApprovalDialog](../frontend/src/components/BrowserApprovalDialog.vue) | **2** · 取消本次任务、处理中… / 确认发送 | — | — | 2 → 2 |
| [站点授权 · BrowserAuthorizations](../frontend/src/components/BrowserAuthorizations.vue) | **12** · 网站授权与审计、刷新、关闭、浏览器、已授权、审计历史、接管浏览器、重新进入登录页、交还 Agent、关闭连接、撤销授权、更早记录 | — | — | 12 → 12 |
| [浏览器进度 · BrowserExecutionProgress](../frontend/src/components/BrowserExecutionProgress.vue) | **2** · 刷新进展、查看实时浏览器 | — | — | 2 → 2 |
| [浏览器实况 · BrowserLiveView](../frontend/src/components/BrowserLiveView.vue) | **4** · 当前阶段仅能人工核对，交还后不会自动执行剩余提交 / …、动态操作〔action L74〕、刷新画面、全屏查看 | — | — | 4 → 4 |
| [浏览器操作 · BrowserTaskControls](../frontend/src/components/BrowserTaskControls.vue) | **1** · 复制示例 | **3** · 自主完成网页目标、起始页面地址 / 只读页面地址、勾选〔L79〕 | **3** · 高级选项 · 指定步骤或固定页面、文件要求 · 单份最多 64 MiB、网站需要登录时怎么办 | 7 → 7 |
| [浏览器交接 · BrowserTaskHandoff](../frontend/src/components/BrowserTaskHandoff.vue) | **2** · 正在继续… / 我已完成，继续执行、重试 | — | — | 2 → 2 |
| [业务连接 · BusinessConnectionsPanel](../frontend/src/components/BusinessConnectionsPanel.vue) | **7** · 添加连接、保存连接和操作范围、操作记录、停用 / 启用、更新授权、更新凭据、仅核验结果 | **5** · 名称、业务接口根地址、访问令牌、允许修改的字段、新访问令牌 | **1** · 核验详情 | 13 → 13 |
| [业务工作区 · BusinessWorkspace](../frontend/src/components/BusinessWorkspace.vue) | **15** · 刷新业务资料、动态操作〔section L35〕、条记录 · 第 版、查看资料、新建系列、追加资料、创建、保存并保留历史、取消、收录、修订此稿、触发操作〔L54〕、设置自动执行、开启自动执行、暂停 | **10** · 对象版本、业务对象视图、资料系列、系列名称、标题、发生日期、原文网址、内容、已发布工序、间隔（分钟） | **2** · 本次变更依据、查看原文 | 27 → 27 |
| [企业系统 · CompanyPortals](../frontend/src/components/CompanyPortals.vue) | **1** · 重试 | — | **1** · 打开链接〔L37〕 | 2 → 2 |
| [连接管理 · ConnectionWorkspace](../frontend/src/components/ConnectionWorkspace.vue) | **3** · 数据库、API、数据库连接 / API 数据服务 | — | — | 3 → 3 |
| [本机配对 · DesktopBrowserPairing](../frontend/src/components/DesktopBrowserPairing.vue) | **4** · 管理桌面助手、连接电脑、确认断开、返回 / 取消配对 | **1** · 浏览器配对码 | — | 5 → 5 |
| [手动操作 · ManualBrowserComponent](../frontend/src/components/ManualBrowserComponent.vue) | **11** · 重新保存文件、已复制 / 复制、打开网页、开始示范并带入附件 / 开始示范、结束示范、不通过，停止本次办理、结果正确，继续、结果不对、打开网页继续、已登录，确认办理一次、保留进度并停止 | **5** · 输入项〔L212〕、哪里需要调整？（选填）、输入项〔L242〕 ×2、选择文件〔L243〕 | **3** · 查看办理要求、打开链接〔L204〕、查看本轮内容 | 19 → 19 |
| [连接操作 · ConnectorAction](../frontend/src/teamops/ConnectorAction.vue) | **9** · 重新读取、用 Outlook 发送 / 补建 WeTask 工单、核对并重试、关联已有任务、关闭 / 取消、重新核对 ×2、刷新状态、提交中… / 确认关联 | **1** · WeTask 任务 ID | **1** · 核对 SHA-256 | 11 → 11 |
| [外部账号 · DesktopAccounts](../frontend/src/teamops/DesktopAccounts.vue) | **1** · 重新检测账号 | — | **3** · 在本机扫码登录、查看安装与登录说明、打开 WeTask 授权页 | 4 → 4 |
| [业务团队 · DesktopBusinessTeam](../frontend/src/teamops/DesktopBusinessTeam.vue) | **1** · 重新核对 | **1** · 工作组织 | — | 2 → 2 |
| [设备 · DesktopDevicePanel](../frontend/src/teamops/DesktopDevicePanel.vue) | **21** · 刷新助手状态、重新读取、刷新状态、重新获取安装包、自动检测并连接本机、复制配对码、生成配对码、取消 ×2、拒绝配对、确认配对、连接本机、确认撤销、撤销授权、返回个人操作 / 团队工作 · 导入会议与管理 Age…、收起授权 / 管理 Agent 授权、重新读取项目、取消排队、打开草稿、查看列表、收起 / 查看更多操作 | **4** · 本机 WeLink CLI、转写文件夹、我已核对设备指纹、执行电脑 | **3** · 如何开启登录自启？、设备管理、已撤销的设备 | 28 → 28 |
| [桌面通知 · DesktopNotifications](../frontend/src/teamops/DesktopNotifications.vue) | **3** · 关闭桌面提醒 / 开启桌面提醒、发送测试提醒、重新读取提醒状态 | — | — | 3 → 3 |
| [更新标记 · DesktopUpdateBadge](../frontend/src/teamops/DesktopUpdateBadge.vue) | — | — | — | 0 → 0 |
| [更新提醒 · DesktopUpdateNotice](../frontend/src/teamops/DesktopUpdateNotice.vue) | **1** · 稍后再更新 / 关闭更新提示 | — | — | 1 → 1 |
| [更新状态 · DesktopUpdateStatus](../frontend/src/teamops/DesktopUpdateStatus.vue) | **2** · 正在发送请求… ×2 | — | — | 2 → 2 |
| [安装引导 · DesktopWelcome](../frontend/src/teamops/DesktopWelcome.vue) | **11** · 关闭连接提示、管理权限和桌面提醒、稍后再说、重新检测 ×2、手动连接 ×2、连接这台电脑、指纹一致，确认授权、指纹一致，仅配对、改用这台电脑 | — | **5** · 打开本机助手、下载并连接、已安装，打开助手、更多方式、下载 | 16 → 16 |
| [设备权限 · DevicePermissions](../frontend/src/teamops/DevicePermissions.vue) | **2** · 保存权限、取消 | **3** · 读取 WeLink 会议和转写 / 读取专用文件夹中的…、发送消息到、在本机独立浏览器操作网页 | — | 5 → 5 |
| [桌面助手 · WeLinkAssistant](../frontend/src/teamops/WeLinkAssistant.vue) | — | — | — | 0 → 0 |
| [安装包 · WeLinkInstaller](../frontend/src/teamops/WeLinkInstaller.vue) | — | — | **4** · 下载 ×2、其他系统、核对安装包 SHA-256 | 4 → 4 |
| [项目会议 · WeLinkProjectMeetings](../frontend/src/teamops/WeLinkProjectMeetings.vue) | **6** · 从 WeLink 选择会议、刷新绑定、解除绑定、取消、确认解除、收起 / 查看全部绑定（ | — | — | 6 → 6 |
| [周期会议 · WeLinkSeriesAutomation](../frontend/src/teamops/WeLinkSeriesAutomation.vue) | **12** · 收起上场回顾 / 回顾上场行动项、刷新进展、查看上场纪要、重新读取、打开纪要、收起处理记录 / 近 30 天处理记录、查看本场纪要、上一页、下一页、刷新记录、暂停自动处理、保存设置 / 授权并开启 | **5** · 允许组织模型整理纪要、自动派发已核验的明确交办、未指定期限时，会议后几天截止（1 至 30 天）、默认验收标准、将补查范围从 3 天延长至 30 天 | **2** · 打开链接〔L154〕、会后自动处理 已开启 · 自动派单 / 已开启 | 19 → 19 |
| [助手任务 · WeLinkTasks](../frontend/src/teamops/WeLinkTasks.vue) | **11** · 会议列表 ×2、返回修改、确认发送、核对消息、生成私密草稿、发送消息、获取会议列表、绑定本次、绑定整个周期、导入转写 | **7** · 接收对象、消息内容、关联项目、我已获得转写内容的导入授权、允许使用组织配置的模型整理内容、绑定会议到项目、会议日期 | **3** · 为什么有些会议只能绑定本次？、没有找到会议？、如何准备转写文件？ | 21 → 21 |
| [自动处理工单 · WeTaskAutomatic](../frontend/src/teamops/WeTaskAutomatic.vue) | **1** · 管理 AI 成员 / 添加 AI 成员 | — | **1** · AI 自动分配 · 未开启 / 已开启 | 2 → 2 |
| [工单委派 · WeTaskCrew](../frontend/src/teamops/WeTaskCrew.vue) | **4** · 查看〔L112〕、正在打开… / 委派 AI 成员、协作记录、刷新委派状态 | — | — | 4 → 4 |
| [工单详情 · WeTaskDetail](../frontend/src/teamops/WeTaskDetail.vue) | **8** · 刷新状态、正在接管… / 改为手动处理、正在重新分配… / 重新自动分配、动态操作〔begin L262〕、移除附件、选取本机文件、正在提交… / 确认提交、返回 / 取消 | **3** · 进度百分比、填写成果说明，或选用 AI 成果、本机文件。 / 说明…、选择文件〔L295〕 | **1** · 查看原单 | 12 → 12 |
| [附件授权 · WeTaskFilesConsent](../frontend/src/teamops/WeTaskFilesConsent.vue) | **1** · 重新核对 | **1** · 同时提交 份成果到 WeTask 项目 的工单 （第 … | — | 2 → 2 |
| [工单待办 · WeTaskInbox](../frontend/src/teamops/WeTaskInbox.vue) | **5** · 查看全部待办 / 成果待审核、重试 / 刷新 WeTask、动态操作〔selected L81〕、复制编号、仅看前两项 / 查看全部 WeTask 待办 | — | — | 5 → 5 |
| [工单审核 · WeTaskReview](../frontend/src/teamops/WeTaskReview.vue) | **3** · 重试、确认提交 / 份附件到 WeTask、先添加说明 | — | **1** · 查看执行记录 | 4 → 4 |
| [工单范围 · WeTaskScope](../frontend/src/teamops/WeTaskScope.vue) | **3** · 正在保存… / 保存授权、正在更新… / 暂停自动分配、撤销修改 | **1** · 勾选〔L73〕 | **1** · 核对本组织资料授权 / 资料授权 | 5 → 5 |

## 资料、画布和成果（21）

| 模块 | 操作 | 字段 | 链接与展开 | 合计 |
| --- | --- | --- | --- | --- |
| [画布操作 · CanvasAction](../frontend/src/components/CanvasAction.vue) | **3** · 继续上次草稿、正在打开… / 编辑最新简报、关闭画布 | — | — | 3 → 3 |
| [成果评审 · CanvasReviews](../frontend/src/components/CanvasReviews.vue) | **15** · 画布评审 · 项待处理、返回评审列表、追加意见到草稿、标为已阅、撤回评审、仅回复发起人、@ AI 成员、@ 同事、管理 AI 成员、重新读取、发起评审、刷新记录、上一页、下一页、第 版 | **7** · 我的评审意见、选择 AI 评审成员、评审组织、共同项目、选择评审同事、评审要求、确认将以上要求和选区 / 全文交给所选评审人 | — | 22 → 22 |
| [画布工具 · CanvasTools](../frontend/src/components/CanvasTools.vue) | **13** · 改专业点、扩写、核对数据、取消选区、@ 评审、原文与版本、收起、开始核对、查看、恢复到草稿、导出第 版、替换选区、保留原文 | **5** · 选择核对依据、定位词、查看版本、选择导出格式、我已核对数字变化 | **3** · 资料 · · 第 版、实际核对的资料片段、所选原文 | 21 → 21 |
| [引用来源 · CitationAnchor](../frontend/src/components/CitationAnchor.vue) | **3** · 切换〔L47〕、关闭、在工作区查看 | — | **1** · 打开原网页 | 4 → 4 |
| [图形预览 · DiagramPreview](../frontend/src/components/DiagramPreview.vue) | — | — | — | 0 → 0 |
| [版本对比 · DocumentComparison](../frontend/src/components/DocumentComparison.vue) | **2** · 生成合并草稿、返回本地草稿 / 关闭对比 | **1** · 保留本地段落 / 保留服务器段落（已删除） | **3** · 原稿第 版、合并预览、对照两份全文 | 6 → 6 |
| [文件预览 · FilePreview](../frontend/src/components/FilePreview.vue) | **4** · 下载原文件、关闭、上一页、下一页 | — | — | 4 → 4 |
| [财报图表 · FinancialReportChart](../frontend/src/components/FinancialReportChart.vue) | **3** · 柱状图、折线图、饼图 | — | — | 3 → 3 |
| [交互财报 · InteractiveFinancialReport](../frontend/src/components/InteractiveFinancialReport.vue) | **12** · 重试 ×2、AI 报告、自助分析、数据明细、基于数据继续分析、折线图、柱状图、恢复默认、保存当前分析、上一页、下一页 | **2** · 数据集、分析指标 | — | 14 → 14 |
| [资料详情 · LibraryEntryView](../frontend/src/components/LibraryEntryView.vue) | — | **3** · 查看、资料历史记录、资料视图 | — | 3 → 3 |
| [文档编辑 · NativeDocument](../frontend/src/components/NativeDocument.vue) | **17** · 动态操作〔mode L263〕、重新载入当前版本 / 重新载入最新版本、保存文档、下载草稿 / 下载文档、比较服务器版本 ×2、更多文档操作、下载合并前的本地稿、处理版本冲突、载入图片、收起引用、加粗、斜体、标题、列表、链接、打开〔L308〕 | **1** · Markdown 原文 | **1** · 下载项目中第 版 | 19 → 19 |
| [原件协作 · OfficeCollaboration](../frontend/src/components/OfficeCollaboration.vue) | **10** · 退出编辑、关闭协同窗口、保存到工作台、刷新保存状态、取消、确认结束并撤销授权、进入协同、结束协同、重新读取、返回工作台 | — | **1** · 成员与权限 | 11 → 11 |
| [原件编辑 · OfficeEditor](../frontend/src/components/OfficeEditor.vue) | — | — | — | 0 → 0 |
| [协作邀请 · OfficeInvitations](../frontend/src/components/OfficeInvitations.vue) | **4** · 移除、邀请、重试、确认邀请并进入编辑 | **4** · 协同组织、协同项目、邀请同事 · 已选 / 20、确认将第 版的完整原件（含批注、隐藏内容）交给以上同事… | — | 8 → 8 |
| [项目资料 · ProjectLibrary](../frontend/src/components/ProjectLibrary.vue) | **20** · 管理分类、刷新资料、添加资料、重试、切换〔L60〕、独立资料、整理名称与分类、连接管理、收起 / 技术文件、批量管理原始文件、触发操作〔L71〕、连接设置、上移分类、下移分类、分类、添加分类、取消 ×2、保存中… / 保存分类、保存中… / 保存整理 | **5** · 搜索项目资料、分类名称、显示名称、分类、归入已有资料 | — | 25 → 25 |
| [调研阅读 · ResearchReader](../frontend/src/components/ResearchReader.vue) | **2** · 阅读版、原网页 | **1** · 来源 | **3** · 原文、条来源未能读取、打开链接〔L40〕 | 6 → 6 |
| [资料工作区 · ResourceWorkbench](../frontend/src/components/ResourceWorkbench.vue) | **42** · 查看、转换为 CSV 后使用 / 在线编辑、进入协同 / 协同编辑、用于当前工作 ×2、正在下载 / 下载、删除文件及历史版本 ×2、刷新内容、关闭 ×2、查看原表 / 继续分页查看、继续在线编辑、查看转换数据 ×2、后台转换中 / 确认并转换为 CSV、引用来源、重新加载预览、编辑、检查连接、数据采集、取消、识别、隐藏密码 / 显示密码 ×2、正在验证连接 / 保存修改、库内名称，张、数据视图 / 数据表、正在取数 / 重新预览、快速阅读 ×2、原网页、仍尝试打开、读取最新正文、查看原 Excel、上一页 ×3、下一页 ×3、隐藏技术列 / 显示技术列 | **19** · 粘贴新连接串，自动识别不粘贴也可直接修改下方已拆分的信息、名称、类型、接口地址、访问令牌或密钥、请求方式、返回格式、请求内容、主机地址、端口、数据库名、用户名、密码、连接参数（可选）、DuckDB 文件路径、搜索数据表、例如，SELECT FROM inventory、工作表 / 分片、工作表 | **11** · 新窗口打开 ×2、更多文件操作、下载、下载原文件 ×2、高级查询、新窗口、在浏览器中打开、打开链接〔L526〕、查看官方原文 | 72 → 72 |
| [业务图表 · BusinessChart](../frontend/src/components/presentations/BusinessChart.vue) | — | — | — | 0 → 0 |
| [热力图 · HeatmapPresentation](../frontend/src/components/presentations/HeatmapPresentation.vue) | — | — | — | 0 → 0 |
| [演示视图 · PresentationView](../frontend/src/components/presentations/PresentationView.vue) | — | — | **1** · 下载原文件 | 1 → 1 |
| [任务演示 · TaskPresentation](../frontend/src/components/presentations/TaskPresentation.vue) | **1** · 动态操作〔mode L16〕 | **1** · 筛选任务 | — | 2 → 2 |

## 经验和方法（4）

| 模块 | 操作 | 字段 | 链接与展开 | 合计 |
| --- | --- | --- | --- | --- |
| [验收后复用 · AcceptedMethod](../frontend/src/teamops/AcceptedMethod.vue) | **4** · 下次还要做这类工作？ / 已保存到我的流程、存为我的常用流程、整理为项目方法、不再提示 | — | — | 0 → 4 |
| [方法编辑 · PlaybookEditor](../frontend/src/teamops/PlaybookEditor.vue) | **3** · 提取到空白步骤、正在保存… / 审核并发布、放弃修改并刷新 / 重新加载 | **7** · 方法名称、适用场景、操作步骤、验收标准、注意事项（选填）、发布后有效天数、我已移除敏感信息，确认以上内容可发布给项目成员 / 可… | **1** · 参考我的提交说明 | 11 → 11 |
| [方法库 · PlaybookLibrary](../frontend/src/teamops/PlaybookLibrary.vue) | **16** · 返回列表、从任务整理、返回方法库、搜索、刷新、查看全部时间、整理经验、查看来源任务、从最新版修订、撤回、预填任务、复制给个人助手、审核发布、退回修改、上一页、下一页 | **5** · 验收时间、范围、项目、关键词、浏览器未允许自动复制，请手动复制到获准使用的个人助手 | **2** · 本版关联 项 · 已验收 项 · 返工 项、步骤与验收标准 | 23 → 23 |
| [个人片段 · PrivateSnippet](../frontend/src/teamops/PrivateSnippet.vue) | **7** · 从 WeLink 摘取、停止接收、接收一次机器人转交、在本机遮盖敏感信息并预览、重新处理、清除并关闭、填入草稿 | **2** · 选中的聊天内容、准备填入的文字 | — | 9 → 9 |

## 已退出主流程并移除的旧页面与组件（21）

下面为基线控件，当前页面已无这些定义。

| 旧模块 | 操作 | 字段 | 链接与展开 | 合计 |
| --- | --- | --- | --- | --- |
| AppSidebar | **2** · 触发操作〔L15〕、设置 | — | — | 2 → 0 |
| ExecutionProblem | **2** · 刷新状态、补充说明 | — | **1** · 查看原因与执行编号 | 3 → 0 |
| ResourceTreeFolder | **7** · 收起目录 / 展开目录、添加内容、新建子目录、重命名、删除目录、触发操作〔L23〕、移动到目录 | — | — | 7 → 0 |
| TacitArtifacts | **14** · 生成草稿报告、动态操作〔activeReport L63〕、下载 Markdown、生成流程图、审核当前流程、通过此版流程、退回修改、取消、按路径校核、核对 个待审核场景、收起 / 查看记录、重试、查看签署时的快照、查看更早审核 | **1** · 流程审核意见 | **4** · 流程输入、输出与步骤、场景提议说明、路径与场景、审核对象和版本指纹 | 19 → 0 |
| TacitCandidates | **22** · 重新生成候选 / 生成候选、确认重新生成、取消 ×5、编辑候选、审核此项、删除候选、新增扩展候选、检查候选结构、提交逐项审核、审核候选集合、移除此依据、添加此依据、保存候选、确认删除候选、通过此版候选、退回此版候选、签署通过此项、退回此项 | **8** · 候选名称、候选种类、所属流程、来源条目键、候选定义（JSON 对象）、引用台账条款、候选集合审核意见、逐项审核意见 | **1** · 展开内容〔L54〕 | 31 → 0 |
| TacitCitation | **4** · 核对原文、上一段原文、下一段原文、收起原文 | — | — | 4 → 0 |
| TacitEntryEditor | **4** · 移除此依据、添加依据、保存条目、取消编辑 | **8** · 勾选〔L45〕、选择项〔L46〕、输入项〔L47〕、（每行一项）、来源、条款、原文引句、条件、条款、步骤等结构（JSON） | **1** · 结构化字段 | 13 → 0 |
| TacitEvidenceReview | **8** · 检索、上一页结果、下一页结果、比对规则、处理这组口径、继续比对、签署对齐决定、取消 | **5** · 查找业务依据、检索范围、处理决定、合并后的完整目标规则（JSON 对象）、决定依据 | **2** · 版本、展开内容〔L75〕 | 15 → 0 |
| TacitFields | — | — | — | 0 → 0 |
| TacitLedger | **20** · 校验问题（）、查看〔L79〕、新增条目、查看原文、编辑条目、确认业务口径、答复此问题、移除、记录补充（保留待确认）、确认解决、取消 ×3、签署确认、确认移除、上一页、下一页、收起原文、生成草稿报告、校验并完成台账 | **4** · 条目类型、查找条目、对本问题的答复、确认依据 | **1** · 待核对 · / 项 | 25 → 0 |
| TacitOntology | **13** · 重新构建模型 / 构建模型、下载 model.yaml、下载 manifest.json、下载 ontology.ttl、刷新记录、发布当前模型、核验目标状态 / 重试发布、发布快照与回执、下载历史模型、下载历史清单、下载历史 OWL 本体、重试读取、查看更早发布 | — | **7** · 展开内容〔L168〕、字段映射、审核依据、业务对象关系 · 项映射至 OWL / 共 项声明、OWL 对象属性 / 仅收录于清单、映射提示、目标服务回执 | 20 → 0 |
| TacitQuestions | **7** · 继续生成 / 生成问题、正在保存本页… / 本页完成后暂停、重新生成、确认重建问题、取消、采纳问题、驳回问题 | — | **1** · 展开内容〔L49〕 | 8 → 0 |
| TacitResultPage | **2** · 上一页、下一页 | — | — | 2 → 0 |
| TacitScenarios | **5** · 生成待审核场景、核对场景与期望值、签署场景与期望值、退回场景、取消 | **3** · 场景输入（JSON 对象）、期望输出（JSON 对象）、场景审核依据 | **1** · 展开内容〔L54〕 | 9 → 0 |
| TacitSources | **15** · 保存范围、选择项目文件、记录专家口述、上传资料、保存来源范围、取消 ×2、保存口述、继续阅读 / 阅读原文、抽取、抽取剩余资料、正在保存本页… / 处理完本页后暂停、收起、回到开头、读下一页 | **9** · 业务目标、纳入范围、地区、适用期间、排除范围、第 版、勾选〔L99〕、记录标题、专家原话 | **2** · 地区、期间和排除范围、已返回的字符区间 | 26 → 0 |
| KnowledgeView | **3** · 搜索 Ref、在线查看、下载 | **2** · 处理中… / 上传资料、搜索资料中的内容 | — | 5 → 0 |
| OutputsView | **4** · 动态操作〔search L19〕、正在生成并检查… / 生成文件、在线查看、下载 | **5** · 格式、演示风格、生成要求、使用资料、勾选〔L19〕 | — | 9 → 0 |
| SettingsView | — | — | — | 0 → 0 |
| SheetsView | **3** · 读取概况、下载当前版本、正在处理… / 生成新版本 | **9** · 上传表格、选择项〔L15〕、原列名、新列名、填空列、填充值、新增公式列名、公式、删除完全重复的行 | — | 12 → 0 |
| TacitWorkspace | **2** · 刷新知识台账、查看〔L111〕 | — | — | 2 → 0 |
| WorkspaceView | **8** · 开始规划、个数据连接个抽取正在运行、份表格公式与宏保持原文件版本、份资料份 Ref 可用、个输出PPT、Word 与 Mermaid、添加数据、行、第 版 | — | — | 8 → 0 |
