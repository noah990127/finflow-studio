# 内网站点的增量验收

每次只需交给内网 Agent 这句话。

> 拉取 `codex/teamops`，按 `docs/teamops-workbench-agent.md` 在原站点继续验收。核实运行版本，执行本轮清单，修复后复测并登记证据。报告目标版本、通过版本、实测、复用和受阻项。禁止推送和外传。

## 先看上次验到哪

工具需要 Python 3.11+、Git 和完整提交历史。原生部署另需原有的本机 Docker Compose。使用原站点目录，生产、预发布、不同内网各自独立。它必须位于工作树之外，不能把包含验收数据的目录整体挂进服务。没有原生站点的自有平台可指定每个环境独立的持久目录。

在已审查的新工作树运行。以下命令沿用[任务书](teamops-workbench-agent.md)已核实的站点变量。自有平台先按后文提供运行中的发布编号。

```sh
set -eu
: "${STUDIO_SITE:?必须指定原有仓外站点}"
export STUDIO_SITE
python3 -I scripts/acceptance.py status --json
python3 -I scripts/acceptance.py plan --json
```

| 输出 | 判断 |
| --- | --- |
| `deployed` | 当前核实的运行版本。无法识别时为空，不用最近一次拉取或构建推测 |
| `revision` 与 `previous` | 本次目标与比较起点。默认预估目标为当前工作树的提交，也可用 `plan --revision` 指定已取回的完整提交号 |
| `accepted` | 最近一次全部编号有有效通过证据的提交。重发同一提交时还要看本批次的 `passed` |
| `active` | 当前清单能否用于回填。预估、部署中、版本不明确和漂移时禁止回填 |
| `changes`、`files` | 逐个提交的新增或改动说明、具体补验动作、文件与影响范围。A、M、D 分别为新增、修改、删除。移动按旧路径删除、新路径增加计算 |
| `direct`、`linked`、`required` | 直接改动、下游关联和本轮剩余待测。以 `required` 为准，逐项读 `cases` 的原因、任务书原编号和 `changes` 对应的补验条件 |
| `reused` | 沿用的项。每项保留最初实测的 `tested` 和 `evidence`，无原始证据的项不能跳过 |
| `warnings`、`blocked` | 扩大范围原因及禁止回填的原因。错误退出时禁用缓存报告，修复原因后重跑 |

若目标已在运行且运行身份通过核对，直接继续。全部通过时无需再次执行。新增版本必须重新生成计划。只改普通说明、不部署服务时，不必为了验收触发一次部署，也不得将文档提交标成已部署版本。

## 原生 Compose 会自动登记

按[站点升级要求](teamops-site.md)完成来源审查、备份、站点锁和上线前检查。在获准的测试环境才执行以下部署命令。

```sh
python3 -I scripts/studio_site.py check --live --site "$STUDIO_SITE"
python3 -I scripts/studio_site.py deploy --site "$STUDIO_SITE"
python3 -I scripts/acceptance.py status --json
```

部署开始先冻结旧结果。等待服务就绪，核对工作树、镜像版本、Web、Java 所有副本、Worker、浏览器池以及启用的桥接网关。服务版本与预期不一致、部署中断、工作树含未归档改动、来源不明均不能记为业务通过。先排查并重新部署可追溯版本。查看计划、登记证据和最终核验时会再次核实容器身份。

运行检查使用本机 Docker 元数据，不调用员工 WeLink CLI。员工电脑上的助手版本、企业网关路由、实际授权与上游结果仍需根据场景核实。内网修复要在本地留存可追溯提交或独立适配版本，禁止把未提交代码当作上游原版。

## 内网自有部署平台

继续用原平台，不启动额外 Compose。平台在切换前提供唯一的非敏感新发布编号 `NEXT_DEPLOYMENT_ID`，同时从当前运行实例读取 `STUDIO_DEPLOYMENT_ID`。首次接入没有本站历史时允许缺少旧编号。已有记录却读不到旧编号时将扩大为全量。

```sh
: "${NEXT_DEPLOYMENT_ID:?本轮发布编号}"
python3 -I scripts/acceptance.py invalidate --source external --evidence "$NEXT_DEPLOYMENT_ID"
```

暂停成功才能切换。在原发布流水线的成功回调里，读取实际运行的发布编号和所有产品镜像对应的完整 Git 提交 `RUNNING_SHA`，核对所有副本一致且已就绪。再次从平台读取并导出 `STUDIO_DEPLOYMENT_ID`，以后每次查询、回填和验收都刷新它。禁止从目标版本、结果单或历史库反推运行编号。失败或无法核实则停止回填，不能发成功回执。

```sh
: "${STUDIO_DEPLOYMENT_ID:?从发布平台重新读取当前运行编号}" "${RUNNING_SHA:?已核实的部署提交}"
export STUDIO_DEPLOYMENT_ID
test "$STUDIO_DEPLOYMENT_ID" = "$NEXT_DEPLOYMENT_ID"
test "$RUNNING_SHA" = "$(git rev-parse --verify HEAD)"
python3 -I scripts/acceptance.py deployed --source external --revision "$RUNNING_SHA"
python3 -I scripts/acceptance.py status --json
```

此模式依赖内网流水线提供真实运行信息。每次实际发布使用新的唯一编号。相同成功回执重试不会清空已填结果，迟到的旧批次无效。外置 MCP、SSO 规则、企业适配代码、桌面发行通道等未放在原生站点挂载内的依赖，由流水线将非敏感版本写入站点下的 `acceptance-context.json`，同一轮部署开始前写好。不要写入每次变化的时间或产品 SHA。工具对比文件内容。配置轮换、外部适配变化和站点迁移会扩大验证范围。

## 实测与交付

1. 确认 `active=true`，发布版本与测试工作树一致。打开 `$STUDIO_SITE/acceptance/active.md` 和 `active.json`。预估文件名为 `plan.md` 和 `plan.json`。只读报告，不在报告中改状态。任务书里的审批、授权与安全要求始终有效。脚本列表是定位线索，先查参数、依赖、隔离环境和授权。不能盲目重复派单、发信或用健康检查代替真实业务。
2. 按 `results` 指向的文件填写 `cases` 中已实测编号的 `status`、`evidence`。保留 `run`、`revision`、`version`。整项通过填 `PASS`，有失败填 `FAIL`，缺账号授权、环境、证据或场景不完整填 `BLOCKED`。未执行的两字段均留空。证据号为内网报告或问题单的真实索引，仅允许 3 至 80 位字母、数字、点、短横线和下划线。禁止令牌、工号、网址、原文和截图。工具核对证据编号和版本，证据真实性、覆盖范围须由内网验收人核实。
3. 可逐批登记，只有一份有效结果单。并行验收用不同的临时副本和 `record --file`，第二份因过期被拒时，刷新状态并把仍需登记的证据合并至新单。不要仅替换旧文件的版本号。每个失败和恢复过程写入本站历史。修复部署后只用新单复测，不能搬用部署前的在途结果。
4. 如果额外发现风险，可用 `python3 -I scripts/acceptance.py reopen --cases M02,M03 --issue "$ISSUE_ID"` 重新打开对应项和联动项。此处为会议问题的用法，`ISSUE_ID` 取真实内部问题号。范围只能增加，不能手工删减。

```sh
python3 -I scripts/acceptance.py record --json
python3 -I scripts/acceptance.py history --limit 5 --json
python3 -I scripts/acceptance.py verify --json
```

没有待测项时跳过 `record`。发布门禁以现场执行 `verify` 的退出码为准。0 表示当前版本在当前部署上的 32 项证据闭合，1 表示有未测、失败或受阻，2 表示身份、环境或输入不可信。任何非零都不能报通过。通过不会自动发布、触发外发或替代审批。站点下 `acceptance/history.sqlite` 保存每次状态，按内网敏感数据保护并使用 SQLite 一致性备份。保留原站点，禁止跨环境复制为基线。历史丢失须全量重建。

## 哪些会重跑

- 首次没有可信历史时全量。以后从上次部署沿 Git 提交链逐次检查，包含中间提交、合并分支、回退过的改动和当前总差异。复用的是上次逐项通过证据。上次失败、受阻、未测项和未完成的补验条件自动结转。
- [影响规则](../scripts/acceptance_impact.py)按路径及关联关系扩大范围。例如会议绑定会影响会后运行、纪要、交办、待办与管理简报。修改验收编号内的细则也触发该项和下游。每次实际部署至少核实 P01、T04、S01。上轮全部通过且同版重新部署时，配置和运行身份无异常则沿用其他 29 项。
- 共享契约、认证、迁移、依赖、未知文件、缺少同步记录、编号不全、矩阵外任务要求变化、部署中断、无法确认历史、回滚或分叉均扩大为全量。验收规则无法感知未向站点或流水线登记的外部变化，发现后应更新适配版本并核实运行状态。
- 代码维护者每次先暂存代码和测试，再执行下方命令。文字按实际行为填写，`--extra` 只能追加。生成后再次修改代码必须重新生成。已有条目不能删除或篡改。

```sh
python3 -I scripts/acceptance_doc.py update --summary "$SUMMARY" --verify "$VERIFY" --extra "${EXTRA_CASES:-}"
git add docs/teamops-workbench-agent.md
python3 -I scripts/acceptance_doc.py check
python3 -I scripts/acceptance_doc.py check --base "$BASE" --head HEAD
```

最后一条在提交后执行，`BASE` 为已核实的旧远端版本。仓库的 `.githooks` 提供本地提交和推送检查。新开发工作树无其他钩子时可执行 `git config --local core.hooksPath .githooks`，有其他钩子时合并调用。发行检查脚本也执行验收文档和测试检查。[GitHub Actions 配置模板](../deploy/internal/acceptance.yml)可供有工作流权限的维护者启用，模板本身不会触发远端检查。
