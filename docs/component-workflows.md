# Studio 组件工作流

[人员任务热力图与项目风险报告工具参数](project-report-tools.md)

## 工作台操作

通过对话描述业务目标、输入资料和成果。到网页工序时，按提示登录和示范。首次验收后保存示范，下一轮才重放。验证重放前请确认业务允许再执行一轮。

- 打开「工序与版本」，选择资料并点击「应用到本轮」。返回后点击「执行」。下一轮恢复默认输入。断点恢复沿用原输入快照。
- 修改处理要求或重新示范单步会创建新版本。保存不会触发执行。重新示范需要在下次执行到该步骤时操作，排在前面的步骤也会执行。
- 选择历史版本可对照当前版本。恢复会用历史步骤和当前模型配置创建新版本，保留历史记录。请重新检查分享和调度绑定。
- 「继续执行」保留已完成步骤。网页结果不明确时，请到业务网站核实并记录真实结果。无法确认时保留待核对状态。核对不会自动补发或生成缺失的下载文件。

## 从对话到执行

`work.plan_components` 保存有序组件、输入关系和业务分组。每个组件使用稳定的 id。前序步骤在 dependsOn 中声明，inputs 按别名绑定资源或步骤结果。多个相邻组件可以归到同一道工序。

`work.run_components` 首次派发检查授权和版本，将计划编译为 FixedWorkDefinition，归档后交给固定执行队列。重复派发同一计划返回已关联的执行。后续运行使用同一固定执行器。业务分组展示执行状态。

以下示例使用虚构网站。

```json
{
  "title": "周会风险分析",
  "description": "导出例会记录，列出阻塞事项和负责人。",
  "components": [
    {
      "id": "export",
      "tool": "browser.guided",
      "dependsOn": [],
      "arguments": {
        "stepTitle": "导出记录",
        "url": "https://meeting.example.org/",
        "goal": "下载当前周会的 Markdown 记录",
        "download": "*"
      }
    },
    {
      "id": "brief",
      "tool": "prompt",
      "dependsOn": ["export"],
      "arguments": {
        "stepTitle": "分析风险",
        "code": "根据 minutes 列出阻塞事项、负责人和原话。未知信息注明待确认。",
        "inputs": [{"alias":"minutes","stepId":"export"}],
        "outputName": "风险简报.md"
      }
    }
  ],
  "businessStages": [
    {
      "id": "weekly",
      "title": "周会风险分析",
      "goal": "从例会记录提取风险",
      "acceptance": "阻塞事项、责任人与原话一致",
      "componentIds": ["export","brief"]
    }
  ]
}
```

省略 download 时返回办理记录。指定文件名时需恰好匹配本轮一个文件，星号要求本轮恰好下载一个文件。文件格式需适合下游读取。现有 document.generate_bundle 和 browser.delegate 组合仍走原适配器，不与新格式混排。新入口不直接开放原始脚本或 external.update。

## 中断与验证

网页任务以运行和步骤为唯一键保存在 guided_checkpoint。等待时保留运行顺序，释放执行线程。验收后消费同一个任务的结果。服务重启不会恢复已经关闭的浏览器窗口。录制器回执仍经过 Studio 页签转交，重新打开时需连接相同任务。

FixedWorkServiceTest 中的 onePlanRunsRepeatedToolsAndRebindsOnlyCurrentInputs 覆盖动态输入与防重复派发。downloadCheckpointSurvivesRecoveryAndDoesNotRepeatCompletedSteps 覆盖网页回执、重启恢复逻辑、文件传递和不确定结果的拦截。worker-python/tests/manual_recorder_download_smoke.py 用本地网页与 Chromium 验证下载和重放。
