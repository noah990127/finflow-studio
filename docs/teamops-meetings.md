# 会议、行动建议与转写运维

按标题查询、核对指令修订、回顾上场行动项和给参会人发送带附件的纪要，见[会前回顾与纪要外发](teamops-meeting-followup.md)。

## 领导和主持人如何使用

在团队工作台选择有管理权限的组织、部门或项目。临时交办直接在新任务里写一句话，例子是「请陈静本周五下午 3 点前提交周报，验收标准列出三项风险」。整理后核对负责人、截止、验收标准和独立验收人。内容不齐时可以先保存草稿。

需要保留来龙去脉的工作，从「会议」导入文字、字幕或录音。填写实际会议时间，浏览器会一并传入时区。选择参会人前请核对共享范围。第 1 版默认只供主持人查看。发布前主持人可显式委托一位本范围的管理者协管，参见[重复事项和会议交接](teamops-meeting-quality.md)。确认发布后，仍在授权范围内的参会人可读会议原文、发布的纪要及后续更正。原始录音仅主持人可回放。组织领导也不会自动获得其他人会议的访问权。

如通过企业日历和受信转写接入，可按[日程与项目关联规则](teamops-agenda.md)一次性绑定系列，临时会可单独选择。已绑定的日程提供项目会前简报。主持人可以预先授权后续确切范围内的可信发言直接派单，会议本身仍保留为草稿。发布纪要、发送 Outlook 邮件和向 WeTask 建单各自需要确认。

手工导入时，发布纪要和派发工作分两次确认。行动建议包含可定位的原始片段。可选取建议生成草稿，也可直接选原文片段补建任务。同一句话包含多位明确的负责人及动作时，会拆分为可独立核对的片段。每个片段最多直接创建一项任务。对相近事项，可关联同范围未结任务。无法区分的多项工作可以在导入前用换行或分号分隔。任务的授权读者可以看见所引片段及发言人和时间，无法仅凭任务访问整场会议。使用前请检查所引片段中有无无关的敏感内容。

## 输入和输出约定

所有接口前缀为 `/api/teamops/{tenant}`，使用现有登录会话。写请求携带唯一 `requestId`。同请求重试返回已有记录，复用请求号更改输入会冲突。服务端根据当前角色、组织和项目再次校验，忽略客户端声称的发起人。服务器返回 UTC 时间，前端按用户时区显示。

| 请求 | 参数与返回 |
| --- | --- |
| POST /intake | text、unitId、projectId、timeZone、allowModel、requestId。返回 mode、warning、items、minutes，只写建议运行记录 |
| POST /meetings | 在上述字段外添加 title、agenda、participants、heldAt。返回带原始片段、纪要和行动建议的会议草稿 |
| POST /meetings/upload | multipart 表单提供 file 和 JSON 字符串 request。request 同创建会议，text 留空。上传音视频需明确 consent=true |
| POST /transcriptions | 同一表单提交已获授权的录音，返回 202 和转写编号。完成后以相同编号读取会议草稿 |
| GET /transcriptions | 本人未完成的录音、进度、状态、下次重试时间和过期时间 |
| POST /transcriptions/{id}/resume 或 cancel | 提交 requestId，立即重试或停止转写并删除未完成录音 |
| GET /meetings?page=1 | 每页 20 条，仅返回授权范围内的会议摘要和总数 |
| GET /meetings/{id} | 读取当前版本、原文片段。主持人同时看到建议和 linkedTasks 片段到任务的对应关系 |
| POST /meetings/{id}/confirm | 主持人提交 version、minutes、confirmed=true、requestId。首次发布或追加更正，使用乐观版本校验。参会人授权已变化时拒绝发布 |
| GET /meetings/{id}/versions/{version} | 查看历史纪要、版本、操作者和时间。发布后第 1 版仅原主持人可见 |
| GET /meetings/{id}/recording | 主持人读取留存期内的原始录音，支持 HTTP Range，响应禁止缓存 |
| POST /tasks | 传入 meetingId、segmentId、与会议相同的组织和项目，以及常规任务字段。后端从已发布会议提取证据。不能自行指定证据文本 |

纪要含 topics、facts、opinions、decisions、risks、questions 六个字符串数组。每类最多 100 条，每条 1 至 2000 字，总计不超过 10 万字。行动建议为独立 items 数组，最多 100 条。认领、交付、验收继续使用正常任务状态机。

支持 UTF-8 TXT、MD、SRT、VTT，文本文件上限 1 MiB。粘贴文本或解码后的转写上限 10 万字、5000 段。识别带时间的发言如 `[00:03:45] 林总：行动项：陈静提交周报`。Whisper 提供分段时间，无法识别的发言人或时间留空。MP3、WAV、M4A、MP4、MOV、MKV 上限 100 MiB，还受网关和服务上传限制。

## 模型边界

- 默认只做本地规则整理。按「议题、事实、观点、决策、风险、待澄清」等明确标记分类。负责人只匹配授权名单，重名、多人和疑问保留待确认。日期支持今天、明天、后天、本周五、下周三等表达。日期基于会议时间解析，一句话交办基于提交时间。没有具体时刻时会标明建议时间，多个日期或无效时间留空。
- 先核对组织授权。`FINFLOW_TEAMOPS_MEETING_MODEL_ENABLED=auto` 复用已启用的[站点模型](teamops-model-configuration.md)，`false` 强制本地规则，`true` 兼容老站点的固定推理 API。请求还须明确设置 `allowModel=true`。会议音视频由本地 Whisper 提取文字，独立模型只接收带编号的文字片段。会过滤已知成员名和账号、常见邮箱、号码、部分凭据及链接。这是尽力脱敏，专有名词、未登记人员和其他敏感事项可能保留。外发前按组织政策判断，涉密会议关闭模型。
- 模型使用既有 WorkerClient.fixedWorkModel 的快照和无工具推理。结构校验拒绝任意增加字段、伪造片段号和无原文支持的决策。模型不能指定负责人、日期或审批结果。输入超过 3.2 万字、模型不可用或结果不符合结构时，返回本地规则结果和原因。仍需人工核对事实。
- 建议及模型版本、输入哈希、运行耗时保留在 team_intake_run。会议和文本保存在 team_meeting、team_meeting_segment，参会名单在 team_meeting_participant，纪要各版保存在 team_meeting_minutes。通过 team_event 审计发布和更正，通知只发给授权参会人。启动执行 team-meetings.sql 创建表和索引，升级前连同对象存储和密钥备份。回退时停用新版本服务，保留新增表和对象供恢复。

## 部署与回收

按 worker-python/pyproject.toml 安装依赖。faster-whisper 1.2.x 使用了 PyAV 19 已移除的解码参数，需使用约束内的 PyAV。离线部署提前准备批准的模型目录，设置 WHISPER_MODEL 为 Worker 可读的本地路径。中文会议使用多语言模型。WHISPER_DEVICE 默认为 cpu，WHISPER_COMPUTE_TYPE 默认为 int8。若启用容器，确保模型目录挂载到 Worker 并在容器中配置相同路径。

Java 端的 WORKER_BASE_URL 指向内部 Worker。工作台录音使用[后台队列和断点恢复](teamops-transcription-recovery.md)，上传完成即可离开页面。单个 Worker 进程一次转写一份录音，音频解码与识别在独立线程执行。录音按片段保存，故障后自动续转。文字、字幕及旧版 /meetings/upload 保留同步接口，同时最多 4 个同步请求，每位发起人最多 1 个，繁忙返回 429。相同请求号重试原请求可以避免创建两条会议。

音视频写入既有 BlobStore 的按租户隔离路径。留存天数由 FINFLOW_TEAMOPS_RECORDING_RETENTION_DAYS 控制，默认 30 天。到期后立即拒绝回放，后台每小时清理最多 100 份，失败下次重试，监控日志中的 retention retry 和 cleanup failed。可通过 finflow.teamops.recording-cleanup-ms 调整清理频率。启用 S3 时还须检查历史版本、备份及多实例本地缓存清理策略。清理存储时需同时核对 team_meeting 和 team_transcription 两张表中的引用，避免误删未完成的录音。音视频到期不清除会议文字、纪要、审计和已引用证据，需另行制定其保留政策。

## 可复现验收

从仓库根目录运行 Java 业务测试、S3 SDK 回环传输测试和 Python 解码检查。S3 回环验证只覆盖客户端读、缓存、删除和失败清理，真实云存储策略需在部署环境另测。

    (cd backend-java && mvn -Dtest=TeamMeetingTest,TeamS3CacheTest test)
    (cd worker-python && .venv312/bin/python -m pytest -q tests/test_document_parser.py)

真实转写验收需要已安装的 Python Worker、Whisper 模型和一段获准使用的语音。可用支持 flite 的 FFmpeg 在本地生成非敏感测试材料。以下命令使用单独终端运行 Worker，tiny.en 仅用于英文连通性验收。

    ffmpeg -f lavfi -i "flite=text='Please send the monthly report tomorrow. We need a final review of the budget by Monday.':voice=slt" -ar 16000 /tmp/teamops-speech.wav
    cd worker-python
    WHISPER_MODEL=tiny.en .venv312/bin/python -m uvicorn app.api.app:app --host 127.0.0.1 --port 19092

另一个终端从仓库根目录启动集成测试。测试使用独立内存数据库和本地测试存储，验证真实转写、时间戳、重试、文件字节一致性及到期访问和删除。

    cd backend-java
    WORKER_BASE_URL=http://127.0.0.1:19092 TEAMOPS_TEST_WAV=/tmp/teamops-speech.wav mvn -Dtest=TeamMeetingRecordingIT test

本轮使用实际模型 tiny.en、PyAV 18.1.1 及合成英文语音验证转写链路。两个音频请求并发时，健康检查、普通文本解析及两次转写均成功。未用生产录音、在线文本模型或企业 S3 凭证。尚需按目标组织样本核验中文准确率、复杂多人讨论、模型抽取质量和长音频并发容量。
