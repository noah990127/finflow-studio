# 会议录音后台转写和断点恢复

## 使用方法

在「会议 → 整理会议」选择录音或视频，核对时间和范围，向参会人说明录制、转写和留存政策并取得授权后，点击「上传并后台转写」。上传完成后可以关掉页面。重新进入会议页会看到本人的转写队列，成功时会议列表出现仅主持人可见的草稿。检查原文、人物和行动项后再决定是否发布。语音转写不能可靠判断说话人身份，录音中的安排不会自行对外发送或直接派单。

遇到暂时的服务异常，系统自动从上次存好的片段继续。需要时可以点击「立即继续」。多次失败后检查录音内容、编码、模型和 Worker 连通性。若要改用文字或另一份录音，请先选「取消转写 → 确认删除」。这会使当前处理失效、清空暂存文字并安排删除未完成录音。已经送到 Worker 的当前片段可能仍会完成计算，不能再写入纪要。已生成草稿的原录音沿用会议留存策略。

## 部署和边界

- 依次部署 Python Worker、Java 服务和前端。仅允许后端访问内部 Worker。Worker 使用既有的 `WHISPER_MODEL`、`WHISPER_DEVICE`、`WHISPER_COMPUTE_TYPE`。在离线环境中指定一份本地 CTranslate2 模型目录，设置 `HF_HUB_OFFLINE=1` 并按实际中文录音校验识别效果。上传页面上的「允许使用组织配置的模型整理内容」仅控制后续摘要模型。
- 运行数据库初始化清单中的 `team-events.sql` 新增 `team_transcription` 表和索引。使用对象存储或所有实例都可访问的同一存储卷。确认负载均衡器允许上传 100 MiB，Worker 链路允许流式响应且无缓冲，单段响应超时至少 15 分钟。
- MP3、WAV、M4A、MP4、MOV、MKV 支持最长 12 小时、100 MiB。转写最多 10 万字和 5000 段。较长或无法解析的录音请拆分。个人在每个组织最多保留六个未完成录音。每个 Java 进程一次领取一个作业，每个 Worker 进程同时处理一份音视频。
- 新前端录音使用 `POST /api/teamops/{tenant}/transcriptions`，表单包含 `request` 和 `file`，返回 202 和作业编号。沿用现有会议请求结构，同一人同一请求号重复提交相同输入返回原编号，输入改变会拒绝。GET 同一路径只列本人仍有管理权的未完成录音。POST `/{id}/resume` 或 `/{id}/cancel` 提交带 `requestId` 的 JSON。旧的同步 `/meetings/upload` 保留兼容，旧调用方如需断点恢复请迁移到新接口。
- 每个作业上传前先登记对象路径。浏览器上传到 Java 的网络传输尚未完成时，中断后仍需补传。服务端已保存完整录音后，会检查 SHA-256 再开始或继续转写。数据库和存储之间无法原子提交，若进程在写入临时文件时硬退出，仍须按存储策略清理遗留的临时文件。
- Worker 用 PyAV 解码 16 kHz 单声道 PCM，每 115 至 120 秒优先在安静处切分，逐段运行 Whisper 并回传绝对样本位置。Java 将累计文本和下一样本位置一起写入。恢复时 Worker 会重新读取压缩文件并跳过已完成样本，已保存片段不再做语音识别。窗口边缘或多语言切换时可能断句不准，应回听核对。
- 服务中断后的自动重试间隔为 30 秒、2 分钟和 10 分钟，四次失败后暂停。手动继续保留进度，重置尝试次数。Java 进程突然退出后最多等待约 17 分钟的租约到期，再由在线服务接手。旧租约不能覆盖断点或生成另一份纪要。完成时在同一个事务里保存纪要、转移录音引用并清空暂存文字。文本已存好时可跳过 Whisper，重新整理草稿。
- 上传、领取、每次保存和草稿落库均校验权限，主持人或参会人失权后会终止对应作业。录音和未完成作业共用 `FINFLOW_TEAMOPS_RECORDING_RETENTION_DAYS`，从首次提交算起，默认 30 天。失败、暂停和取消都不延长保留期。撤销会先阻止新写入，再按队列清理对象，删除失败会重试。备份、对象存储历史版本和多节点缓存须另按部署策略处理。
- 日常检查可按下列 SQL 查看无个人内容的队列情况。持续积压的 PURGE 需检查存储删除权限和日志中的 `Transcription storage cleanup failed`。不要导出 `payload`、`fragments` 或原始文件路径排障。

```sql
select state, count(*) as jobs, min(created_at) as oldest, min(available_at) as next_check
from team_transcription where state <> 'DONE' group by state;
```

## 复验

```sh
(cd backend-java && mvn -Dtest=TeamTranscriptionTest,TeamMeetingTest package)
(cd frontend && npm run build)
(cd worker-python && python -m pytest -q tests/test_meeting_transcription.py tests/test_document_parser.py)
python3 -B scripts/verify-teamops-transcription.py \
  --worker-python /path/to/worker-venv/bin/python --model /path/to/local-whisper-model \
  --chromium /path/to/chromium
```

最后一项需要 Playwright 和启用 flite 的 FFmpeg。脚本在本地合成一段 270 秒的英文语音，使用独立账号、临时 H2 和本机 Worker。在第一个断点后终止脚本启动的 Worker，核对等待自动续转的状态，关闭浏览器、重新启动 Worker，检查最后只生成一份有前后时间戳的私人草稿。不读取办公软件、个人录音或企业数据。

### 本轮本机结果

独立 H2 和 PostgreSQL 17 各通过 3 项队列测试。Python 通过 4 项音频断点、匿名临时文件测试和 10 项既有文档解析测试。实际运行 Chromium 360 像素宽度、打包的 Java 服务、PyAV 18.1.1 和本地 faster-whisper-tiny，在 115 秒断点处中断 Worker 并关闭页面。重启 Worker 后无需重传或手动续转，得到一份含 3 个按时间排列片段的私人草稿。英文合成语音验证恢复流程，中文多人识别和生产集群恢复仍需独立验证。
