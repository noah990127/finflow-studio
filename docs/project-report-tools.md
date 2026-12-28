# 项目管理报告工具

在 Studio 新建工作，上传 [模拟任务清单](../examples/project-management/inputs/采购平台任务清单.json)，在右侧 Agent 输入以下需求。

> 帮我看看采购平台每个人手上还有几件事，同时在做几件，哪些卡住了。再给我一份带风险矩阵的项目风险报告，标出最需要协调的任务和处理建议。两份报告都用这份清单，以后每周更新后能重新跑。

## Java 工具契约 v1

两个只读工具均返回一份独立的 `.view.json` 成果，内含可离线展示的 HTML。任务表保持原样。使用 `work.plan_components` 时，各工具的业务参数只有 `data`。可以直接提供下面的对象，也可以绑定项目文件或上游任务台账快照。

```json
{
  "project": "采购平台",
  "period": "第三次迭代",
  "asOf": "2026-12-08",
  "people": [{"employeeId": "A018", "name": "陈晓"}],
  "tasks": [
    {"id": "T01", "title": "审批接口联调", "employeeId": "A018", "status": "阻塞", "blocker": "缺少权限", "dueDate": "2026-12-04", "priority":"P0"},
    {"id": "T02", "title": "支付回归测试", "employeeId": "A018", "status": "待开始", "dependsOn": ["T01"]}
  ]
}
```

| 字段 | 约定 |
| --- | --- |
| project、period、asOf | 可选。评估日期使用 YYYY-MM-DD，缺省为运行当天的服务器日期。周期仅供标注，请提前选好本期任务 |
| people | 可选名册，最多 300 人。工号 employeeId 为唯一字符串，姓名 name 可同名。名册内没有任务的人员也会展示 |
| tasks | 最多 500 项，也接受台账快照的 rows。每项需要唯一字符串 id、title、status |
| employeeId、owner | 优先用工号匹配名册。仅有姓名时按 owner 归组，同名人员需要工号。缺少负责人归入未分配 |
| stream、priority、dueDate、blocker、dependsOn、evidence | 可选的工作类别、优先级、截止日期、阻塞原因、前置编号数组和依据原文 |

固定工作流的参数示例，替换为实际的资源 ID，或改为上游 stepId 并列入 dependsOn。

```json
{
  "id": "staffing",
  "tool": "project.workload",
  "dependsOn": [],
  "arguments": {
    "inputs": [{"alias":"plan","resourceId":"替换为任务清单资源ID"}],
    "data": {"$input":"plan","as":"json"},
    "outputName":"人员任务热力图.view.json"
  }
}
```

另一工序将工具名改为 `project.risk_report`，使用独立的 id 和输出名，绑定同一份输入。

## 人员任务热力图

`project.workload` 由 Java 统计件数。手上任务包含并行中、待开始、阻塞和待确认。并行中只计明确正在推进的任务。阻塞优先于进行中，已完成、关闭或取消的任务不计入。无法识别的状态归待确认。点击成员可展开明细。件数不代表工作难度或绩效。

## 项目风险报告

`project.risk_report` 复用工作流配置的模型。Java 提取任务编号、状态、标题、依赖、截止日期、优先级和阻塞原因，以代号区分负责人。姓名、工号、依据原文不作为单独字段发给模型，任务标题和阻塞描述仍可能包含敏感内容。运行时无需联网搜索。模型分析与评分，Java 核验编号存在、未完成、不重复及评分范围，结构有误时自动修正一次。评分依据和措施需结合实际情况复核。

模型最多列出 8 个优先关注的风险，另列已阻塞或逾期的任务。矩阵按可能性与影响分别取 1 至 5 分后相乘，1 至 5 为低，6 至 14 为中，15 至 25 为高。评分分档是本工具的约定。参考英国财政部 [Orange Book D4 与附录 5](https://www.gov.uk/government/publications/orange-book/the-orange-book-management-of-risk-principles-and-concepts) 的原因、事件、影响、应对框架及美国 GAO [Schedule Assessment Guide](https://www.gao.gov/assets/gao-16-89g.pdf) 的依赖、资源和进度风险分析方法。
