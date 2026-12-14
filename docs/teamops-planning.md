# 任务草稿、项目计划与组织历史

## 日常操作

- 交办时先写一句话，选「保存草稿」。在「我的草稿」或任务详情选「编辑草稿」，可以多次保存。期限、验收标准允许暂时空缺。补齐后选「核对并派发」，没有负责人时可以确认创建待分派任务。
- 截止时间之外的「计划开始时间」「任务来源」放在任务的可选设置中。时间按使用者时区填写，服务器以时间点存储。开始时间不能晚于截止时间。它供排期参考，不会自动延期、阻止提前认领或定时派发。
- 「项目」创建或编辑时，展开「项目类型、参与部门与验收说明」可登记类型、优先级、协作部门、描述、风险与应对、验收说明。项目详情可查看，也可在列表中按类型、优先级、描述、可见协作部门搜索。项目验收说明独立于任务验收，项目状态不会改写任务。
- 组织管理员在「组织 → 变更历史」选择成员、部门或项目，可查每一版的操作人和生效区间。指定时间后，第一条是截至该分钟末生效的版本。关联成员和部门按现在的名称显示，记录主体本身使用历史名称。

## 写入与权限

任务沿用 `POST /api/teamops/{tenant}/tasks`。可选 `plannedStartAt`、`referenceType`、`referenceId`。返回的 `sourceType` 和 `sourceId` 由服务端生成。

| 来源 | 标识和限制 |
| --- | --- |
| 默认手动创建 | 任务编号 |
| `manager` | 有权交办的创建人账号 |
| `project` | 当前关联且有管理权限的项目编号 |
| `email`、`integration` | 仅登记人员填写的可共享编号，需 1 至 128 个字符。没有外部读取、发送、回调和真实性背书。保存前核对编号内是否含隐私信息 |
| 会议、Agent、授权会议自动派发 | 由原有受控入口确定，不能通过手工登记伪造。会议任务使用片段编号并保留原始会议关联 |

草稿沿用 `POST /api/teamops/{tenant}/tasks/{id}/actions`。暂存带 `action=SAVE_DRAFT`、`confirmed=false`、当前 `version`、唯一 `requestId` 和完整 `draft`。内层保持 `confirmed=false`，保留原范围、父任务、会议及片段，省略创建时的来源登记字段。服务端重新核对人员、依赖、权限和版本。只有草稿及待确认阶段能暂存，重放同一请求不产生新版本。未确认时不发认领通知。活动中记录草稿和最终版本的验收标准、负责人及起止时间，未发布的草稿活动只向有管理权限的人显示。领导交办后的正式变更继续走改派、延期及验收流程。

项目接口接受可选 `plan` 对象，字段为 `description`、`projectType`、`priority`、`riskNotes`、`acceptance`、`unitIds`。旧客户端省略整个对象时保留已有计划。若提供对象，按完整计划提交。参与部门字段只展示可管理的部门，跨部门记录对下级不可见的部分在更新时自动保留。新增参与部门不会授权其员工读取项目或任务。项目成员权限仍由项目成员列表确定。

`GET /api/teamops/{tenant}/org-history` 只向当前组织管理员开放。参数 `kind` 取 `member`、`unit` 或 `project`，`key` 为账号或对象编号。可选 `at` 为 ISO 时间点，`before` 为排除该版本及以上的分页游标。每次最多返回 20 条，`more` 表示可继续读取。生效区间左闭右开，`until` 为空表示当前版本。查询使用已有管理快照，不向通用事件中复制成员履历。

## 升级与验证

后端启动时通过 `team-org.sql`、`team-tasks.sql` 幂等追加计划字段、参与部门关系、任务来源编号和活动历史字段。先备份并升级后端，再发布前端。旧数据没有历史快照的字段保持空白，旧来源编号回退到已有会议片段或任务编号。回退代码时保留新增列和表。

在仓库根目录执行以下命令。浏览器脚本依赖 Python 3.11+、Playwright、Chromium 和 JDK 21，可传 `--chromium`、`--java`、`--jar`、`--dist`。

```sh
(cd backend-java && mvn -Dtest=TeamPlanningTest,TeamTaskTest,TeamOrgTest package)
(cd frontend && node --test tests/teamPlanning.test.mjs tests/teamTaskComposer.test.mjs && npx vue-tsc --noEmit -p tsconfig.app.json && npm run build)
python3 -B scripts/verify-teamops-planning.py
```

脚本使用隔离数据库和本地账号，验证 360 像素视口多次暂存、未派发前员工收件箱为空、明确确认后只看到正式版本、项目计划修改和历史查询。
