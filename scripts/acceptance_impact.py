"""Reviewed impact rules for the 32 scenarios in docs/teamops-workbench-agent.md.

Use repository-relative Git paths, including both sides of moves. Never inspect
the working tree here. A removed file must have the same impact as an edit.
"""

import re


CASES = {
    "P01": "首次登录与桌面连接",
    "P02": "无提示词起草",
    "P03": "多模态资料",
    "P04": "批量后台处理与通知",
    "P05": "个人记忆与偏好",
    "P06": "草稿自检与修订",
    "P07": "成果画布与多格式交付",
    "T01": "多组织与分层管理",
    "T02": "WeTask 项目关联",
    "T03": "领导交办与拆分",
    "T04": "个人待办与进展回流",
    "T05": "人机交接与原件共编",
    "T06": "领导简报与协调",
    "M01": "会议查询",
    "M02": "自然语言绑定例会",
    "M03": "会前回顾与会后运行",
    "M04": "复杂指令识别",
    "M05": "纪要发送与核实",
    "A01": "创建 AI 成员",
    "A02": "自动委派与认领后准备",
    "A03": "跨系统执行与多成果",
    "A04": "意图识别与连续追问",
    "K01": "个人流程复用",
    "K02": "团队标准审核与复用",
    "K03": "知识权限继承",
    "S01": "长期授权与撤销",
    "S02": "重要操作确认",
    "S03": "防重与回执追溯",
    "I01": "AI 成效对账",
    "R01": "容量与故障恢复",
    "R02": "多实例与租约恢复",
    "U01": "首次使用与窄屏体验",
}

# References for the operator. Several require their own fixtures, OS or services.
SCRIPTS = {
    "P01": ["scripts/verify-workbench-quickstart.py", "scripts/verify-workbench-assets.py",
            "scripts/verify-personal-desktop.py",
            "scripts/verify-desktop-welcome.py", "scripts/verify-desktop-update-ui.py",
            "scripts/verify-desktop-update.ps1", "scripts/verify-windows-installer.ps1 -ExerciseLocks"],
    "P02": ["scripts/verify-workbench-quickstart.py", "scripts/verify-workbench-daily.py"],
    "P03": ["scripts/verify-workbench-daily.py --files 3 --formats docx xlsx pptx pdf"],
    "P04": ["scripts/verify-workbench-daily.py --files 50", "scripts/verify-desktop-notifications.py"],
    "P05": ["scripts/verify-workbench-daily.py", "scripts/verify-agent-crew.py"],
    "P06": ["scripts/verify-workbench-daily.py"],
    "P07": ["scripts/verify-assistant-canvas.py", "scripts/verify-office-formats.py",
            "scripts/verify-workbench-daily.py --files 3 --formats docx xlsx pptx pdf"],
    "T01": ["scripts/verify-teamops-sso.py", "scripts/verify-teamops-hierarchy.py",
            "scripts/verify-teamops-workload-entry.py", "scripts/verify-workbench-assets.py"],
    "T02": ["scripts/verify-teamops-workspace.py", "scripts/verify-teamops-project-questions.py"],
    "T03": ["scripts/verify-teamops-goals.py", "scripts/verify-teamops-handoff.py",
            "scripts/verify-teamops-lifecycle.py"],
    "T04": ["scripts/verify-teamops-day.py", "scripts/verify-teamops-inbox-search.py",
            "scripts/verify-personal-wetask.py", "scripts/verify-teamops-native.py --delivery-reuse"],
    "T05": ["scripts/verify-teamops-handoff.py", "scripts/verify-teamops-staffing.py",
            "scripts/verify-teamops-ai-handoff.py", "scripts/verify-office-loopback.py",
            "scripts/verify-office-collaboration.py", "scripts/verify-teamops-native.py --delivery-reuse"],
    "T06": ["scripts/verify-teamops-workload.py", "scripts/verify-teamops-coordination.py",
            "scripts/verify-teamops-workload-entry.py", "scripts/verify-teamops-shortcuts.py"],
    "M01": ["scripts/verify-teamops-meeting-actions.py", "scripts/verify-teamops-meeting.py"],
    "M02": ["scripts/verify-teamops-series.py"],
    "M03": ["scripts/verify-teamops-series.py", "scripts/verify-teamops-meeting-review.py",
            "scripts/verify-teamops-transcription.py", "scripts/verify-teamops-handoff.py"],
    "M04": ["scripts/verify-teamops-minutes.py", "scripts/verify-teamops-meeting-actions.py"],
    "M05": ["scripts/verify-teamops-minutes.py", "scripts/verify-teamops-connections.py"],
    "A01": ["scripts/verify-agent-crew.py"],
    "A02": ["scripts/verify-wetask-automation.py", "scripts/verify-teamops-ai-handoff.py"],
    "A03": ["scripts/verify-teamops-connections.py", "scripts/verify-browser-desktop.py",
            "scripts/verify-agent-member-work.py"],
    "A04": ["scripts/verify-teamops-agent.py", "scripts/verify-teamops-everyday.py"],
    "K01": ["scripts/verify-teamops-native.py", "scripts/verify-teamops-workflows.py"],
    "K02": ["scripts/verify-teamops-workflows.py", "scripts/verify-teamops-playbooks.py",
            "scripts/verify-teamops-native.py --delivery-reuse"],
    "K03": ["scripts/verify-teamops-playbooks.py", "scripts/verify-teamops-publications.py"],
    "S01": ["scripts/verify-teamops-connections.py", "scripts/verify-teamops-device.py"],
    "S02": ["scripts/verify-teamops-connections.py"],
    "S03": ["scripts/verify-teamops-connections.py", "scripts/verify-teamops-enterprise.py"],
    "I01": ["scripts/verify-teamops-impact.py"],
    "R01": ["scripts/verify-teamops-capacity.py", "scripts/verify-teamops-model-capacity.py"],
    "R02": ["scripts/verify-teamops-cluster.py", "scripts/verify-teamops-device-cluster.py",
            "scripts/verify-teamops-postgres.py --native", "scripts/verify-teamops-postgres.py --workbench",
            "scripts/verify-teamops-postgres.py"],
    "U01": ["scripts/verify-workbench-quickstart.py", "scripts/verify-teamops-day.py",
            "scripts/verify-workbench-assets.py"],
}

# Exact paths only. A new class in a familiar package, a lookalike basename
# or an unreviewed shared dependency must not inherit a narrower rule.
_RULES: dict[str, tuple[set[str], str]] = {}


def _feature(reason: str, cases: str, *, ui="", web="", tests="", team="", assistant="",
             java="", java_tests="", files="") -> None:
    ids = set(cases.split())
    for prefix, names, suffix in (
        ("frontend/src/teamops/", ui, ""),
        ("frontend/src/", web, ""),
        ("frontend/tests/", tests, ".test.mjs"),
        ("backend-java/src/main/java/com/finflow/studio/teamops/", team, ".java"),
        ("backend-java/src/main/java/com/finflow/studio/assistant/", assistant, ".java"),
        ("backend-java/src/main/java/com/finflow/studio/", java, ".java"),
        ("backend-java/src/test/java/com/finflow/studio/", java_tests, ".java"),
        ("", files, ""),
    ):
        for name in names.split():
            path = prefix + name + suffix
            if path in _RULES:
                raise ValueError(f"重复的验收路径 {path}")
            _RULES[path] = (ids, reason)


_feature("个人与团队首页、登录和直达链接", "P01 P02 P03 P04 P05 P07 T01 T02 T03 T04 T05 T06 "
         "M01 M02 M03 A01 A02 A03 A04 K01 K03 S01 S02 S03 R02 U01", web="App.vue")
_feature("个人空间选择与草稿隔离", "P01 P02 P03 P04 P05 P06 P07 T01 T04 T05 A01 A04 K03 S01 U01",
         web="stores/projects.ts", files="scripts/verify-teamops-personal.py",
         java="project/ProjectController project/ProjectService", java_tests="project/ProjectCreationFlowTest")
_feature("会话输入、项目切换与助手工具", "P01 P02 P03 P04 P05 P06 P07 T04 T05 A01 A02 A03 A04 K01 K02 K03 S01 S02 S03 U01",
         web="components/AssistantPanel.vue", files="scripts/verify-agent-header-ui.py scripts/verify-agent-panel-ui.py "
              "scripts/verify-global-agent-input-ui.py scripts/verify-teamops-execution.py")
_feature("共享工作显式打开与可见范围", "P01 P07 T04 T05 K01 K02 K03 S01 S02 U01",
         files="scripts/verify-native-work-sharing.py scripts/verify-share-access-ui.py")
_feature("个人目标、资料暂存与起草", "P01 P02 P03 P04 P05 P06 P07 A04 U01",
         web="components/DailyDesk.vue components/PersonalStart.vue domain/personalStart.ts "
             "domain/dailyIntake.ts domain/dailyCapture.ts domain/dailyDrafts.ts "
             "domain/dailyPreview.ts domain/dailyWork.ts",
         tests="personalStart dailyZeroPrompt dailyIntake dailyCapture dailyWork")
_feature("私人草稿、来源与后台处理", "P02 P03 P04 P05 P06 P07 K03 R01 R02",
         assistant="DailyWork DailyEvidence", web="stores/dailyResults.ts")
_feature("草稿独立核查", "P03 P06", assistant="DailyDraftReview")
_feature("个人偏好与成员记忆隔离", "P02 P05 A01 A04 K03", assistant="WritingPreferences",
         team="CrewMemory", java_tests="teamops/CrewMemoryTest")
_feature("项目工作台、共享工作与任务往返", "P01 P02 P03 P04 P05 P06 P07 T01 T04 T05 T06 "
         "M01 M03 A01 A02 A03 A04 K01 K02 K03 S01 S02 S03 U01", web="views/ProjectWorkbench.vue")
_feature("补充需求与共享会话", "P02 P03 A03 A04 K01 K02 K03 S03 U01",
         web="components/WorkApplicationInput.vue")
_feature("上传、文档解析与来源覆盖", "P03 P04 P06 A03 K03 R01 R02",
         web="domain/fileUpload.ts domain/sourceDrop.ts", tests="fileUpload sourceDrop",
         files="worker-python/app/document_parser.py worker-python/tests/test_document_parser.py "
               "worker-python/app/api/uploads.py worker-python/tests/test_uploads.py")
_feature("成果画布、选区评审和原件", "P06 P07 T05 A03 K03 S01 S02 U01",
         web="components/CanvasAction.vue components/CanvasTools.vue components/CanvasReviews.vue "
             "components/NativeDocument.vue domain/assistantCanvas.ts domain/nativeDocument.ts",
         ui="teamCanvas.ts", tests="assistantCanvas nativeDocument teamCanvas",
         assistant="AssistantCanvasController CanvasReviews", java="knowledge/NativeDocumentController",
         java_tests="assistant/AssistantCanvasTest knowledge/NativeDocumentTest")
_feature("共编邀请、原件保存与回调", "P07 T05 K03 S01 S02 S03 R02 U01",
         web="components/OfficeCollaboration.vue components/OfficeEditor.vue components/OfficeInvitations.vue "
             "domain/officeCollaboration.ts stores/officeRooms.ts", tests="officeCollaboration",
         java="office/OfficeCollaboration office/OfficeController office/OfficeSessionService",
         java_tests="office/OfficeCollaborationTest office/OfficeSessionServiceTest")

_feature("个人首页、收尾草稿与团队待办", "P01 P02 P03 P04 P07 T01 T02 T03 T04 T05 T06 M01 M03 A02 U01",
         ui="PersonalDay.vue PersonalInbox.vue PersonalWeekly.vue personalWeekly.ts morning.ts dayFocus.ts dayClosing.ts personal.ts taskReturn.ts",
         tests="morning dayFocus dayClosing personalWeekly teamPersonal teamInboxEase teamDayActions teamTaskReturn")
_feature("跨组织待办、主管协调与纪要草稿", "P01 P02 T01 T02 T03 T04 T05 T06 M01 M02 M03 S01 U01",
         team="TeamMorning TeamInbox TeamInboxController", java_tests="teamops/TeamInboxTest")
_feature("任务交办、认领、转派与验收", "T01 T02 T03 T04 T05 T06 M03 A02 K02 S01 S02 S03 R01 R02",
         team="TaskQuery TaskRules TaskService TaskWriteAdmission TeamTaskController TeamStages TeamStagesController",
         java_tests="teamops/TeamTaskTest teamops/TeamTaskConcurrencyTest teamops/TeamStagesTest "
                    "teamops/TaskWriteAdmissionTest teamops/TeamReleaseCheckTest")
_feature("任务交办、退回与督办", "T01 T03 T04 T05 T06 A02 S02 U01",
         ui="TaskComposer.vue TaskCollection.vue TaskSnapshot.vue TaskExplorer.vue TaskDelegation.vue "
            "TaskBreakdown.vue taskComposer.ts taskDelegation.ts explorer.ts taskActionDraft.ts taskReception.ts "
            "StaffingPanel.vue staffing.ts", tests="teamTaskComposer teamTaskDelegation teamExplorer "
            "teamActionDraft taskReception teamStaffing", team="TeamStaffing TeamStaffingController",
         java_tests="teamops/TeamStaffingTest")
_feature("交付版本、交接、附件预览与验收后复用", "P07 T01 T04 T05 A02 K01 K02 K03 S01 S02 U01",
         ui="TaskDeliveries.vue TaskDetailPanel.vue taskWorkspace.ts taskDetailFlow.ts PersonalEvidenceField.vue "
            "personalEvidence.ts HandoffPassages.vue", tests="teamTaskWorkspace teamTaskDetailFlow "
            "teamTaskFocus teamPersonalEvidence", team="TeamEvidence TeamEvidenceController TeamTaskDraftLinks",
         java_tests="teamops/TeamEvidenceTest teamops/TeamDeliveryUpgradeTest",
         files="worker-python/app/document_preview.py worker-python/app/office_preview.py "
               "worker-python/tests/test_document_preview.py")
_feature("工作量、协调风险与周报", "P07 T01 T03 T04 T05 T06 A04 K03 S02 U01",
         ui="TeamWorkload.vue WorkReportCard.vue DeliveryRisks.vue TeamBrief.vue TodayPanel.vue "
            "workload.ts workReport.ts deliveryRisks.ts brief.ts briefDrafts.ts todayFocus.ts",
         tests="managerDay workload workReport deliveryRisks briefDrafts teamTodayFocus",
         team="TeamWorkload TeamToday TeamWorkReport TeamReportSources TeamLoadPage",
         java_tests="teamops/TeamWorkloadTest")
_feature("WeTask 项目及工单回写", "T01 T02 T03 T04 T05 M03 A02 A03 S01 S02 S03 R02",
         ui="ProjectWeTask.vue useWeTaskWorkspace.ts WeTaskInbox.vue WeTaskDetail.vue WeTaskFilesConsent.vue "
            "WeTaskReview.vue weTaskInbox.ts weTaskWork.ts usePersonalWeTask.ts", tests="weTaskInbox weTaskWork",
         team="WeTaskProjects WeTaskInbox WeTaskWorkspace WeTaskEvidenceBridge WeTaskPersonalActions "
              "WeTaskPersonalBridge WeTaskQueue", java_tests="teamops/PersonalWeTaskInboxTest "
              "teamops/WeTaskPersonalActionsTest teamops/WeTaskProgressReviewTest",
         files="scripts/teamops_bridge/_todo_actions.py")

_feature("议程、会议检索与绑定", "M01 M02 M03 T01 A04 S01 U01",
         ui="PersonalAgenda.vue MeetingAgenda.vue MeetingPrep.vue MeetingAnswer.vue MeetingRuleDialog.vue "
            "WeLinkSeriesAutomation.vue WeLinkProjectMeetings.vue meetingPrep.ts", tests="personalAgenda "
            "teamMeetingPrep teamWeLinkBindings teamWeLinkSeries",
         team="TeamMeetingLookup TeamMeetingMatches TeamAgentMeetings TeamAgentMeetingIntent "
              "TeamAgentMeetingPlan PersonalAgenda EnterpriseAgenda EnterpriseCalendarBindings",
         java_tests="teamops/TeamMeetingLookupTest teamops/TeamAgentMeetingsTest "
                    "teamops/TeamAgentMeetingIntentTest teamops/EnterpriseAgendaTest")
_feature("周期会议、自动派单与重试", "M01 M02 M03 M04 M05 T01 T02 A02 S01 S02 S03 R02",
         team="TeamSeriesAutomation TeamSeriesProof TeamMeetings TeamMeetingController TeamMeetingReview",
         java_tests="teamops/TeamSeriesDirectivesTest teamops/TeamSeriesProofTest teamops/TeamMeetingTest "
                    "teamops/TeamMeetingReviewTest", files="scripts/teamops_bridge/series.py "
                    "scripts/teamops_bridge/tests/test_series.py local-agent/series.go local-agent/series_test.go "
                    "local-agent/internal/welink/series.go local-agent/internal/welink/series_test.go")
_feature("录音、转写与说话人核实", "P03 M01 M03 M04 S01 R02",
         team="TeamTranscriptions TeamTranscriptionController TeamMeetingTranscript TeamMeetingFiles",
         ui="RecordingQueue.vue transcriptions.ts MeetingSpeakers.vue MeetingCapture.vue",
         java_tests="teamops/TeamTranscriptionTest teamops/TeamMeetingRecordingIT",
         files="worker-python/app/meeting_transcription.py worker-python/tests/test_meeting_transcription.py")
_feature("纪要生成、指令依据与发布", "M01 M03 M04 M05 A03 U01",
         team="MeetingMinutesSkill TeamIntake TeamIntakeRules", java_tests="teamops/MeetingMinutesSkillTest",
         ui="MeetingRecord.vue MeetingOperation.vue meetingOperation.ts minutePresentation.ts "
            "MeetingsPanel.vue meetingApi.ts", tests="minutePresentation teamMeetingOperation",
         files="backend-java/src/main/resources/skills/meeting-minutes/SKILL.md")
_feature("纪要正文、附件与上游回执", "M03 M05 S01 S02 S03",
         team="MeetingMinutesMail", files="local-agent/minutes_test.go local-agent/internal/welink/minutes_test.go")
_feature("企业群配对与交办转接", "T01 T03 T05 M05 A04 S01 S02 S03", team="EnterpriseChat",
         java_tests="teamops/EnterpriseChatTest", files="scripts/teamops_bridge/_chat.py")

_feature("AI 成员、任务依据与交付核验", "P05 P06 P07 T04 T05 A01 A02 A03 A04 K03 S01 S02 S03 R02",
         team="TeamCrewHandoff TeamCrewTasks TeamCrewReports CrewRouting CrewGoalSources CrewNativeSources",
         assistant="AgentCrewCatalog AgentCrewController AgentCrewRuns AgentCrewRunController CrewBrief CrewJobs "
                   "CrewDeliveryCheck CrewDeliveryReview CrewWorkExecutor CrewPlan CrewLeases CrewToolbox "
                   "CrewOutputBrief CrewArtifacts TeamDraftDispatcher",
         java_tests="assistant/CrewBriefTest assistant/CrewDeliveryReviewTest assistant/CrewToolboxTest "
                    "assistant/TeamCrewLeaseTest assistant/TeamDraftDispatcherTest teamops/TeamCrewHandoffTest "
                    "teamops/TeamCrewTasksTest teamops/TeamAgentCrewRunTest")
_feature("成员配置与委派入口", "P05 P07 T04 T05 A01 A02 A03 A04 K03 S01 S02 U01",
         web="components/AgentCrewDesk.vue components/AgentCrewEditor.vue components/CrewWorkOptions.vue "
             "components/CrewDeliveryCheck.vue domain/agentCrew.ts domain/agentCrewRun.ts domain/crewBrief.ts",
         ui="CrewHandoff.vue TeamAutoDrafts.vue", tests="agentCrew agentCrewRun crewBrief")
_feature("WeTask 自动委派", "T02 T04 A01 A02 A03 S01 S02 S03 R02",
         ui="WeTaskAutomatic.vue WeTaskCrew.vue", team="WeTaskAutoDispatcher WeTaskAutomation WeTaskAutomationGuard",
         assistant="WeTaskCrewRouter WeTaskCrewSessions", java_tests="teamops/WeTaskAutoDispatcherTest "
                   "assistant/WeTaskCrewRouterTest assistant/WeTaskCrewSessionsTest")
_feature("已验收做法与团队标准", "P02 T04 T05 K01 K02 K03 S02 U01",
         ui="AcceptedMethod.vue acceptedMethod.ts PlaybookEditor.vue PlaybookLibrary.vue playbooks.ts "
            "PromptLibrary.vue workTemplates.ts TaskGuide.vue taskGuide.ts",
         tests="acceptedMethod teamPlaybooks workTemplates taskGuide", team="TeamPlaybooks WorkTemplates MethodMatch",
         java_tests="teamops/TeamPlaybooksTest teamops/WorkTemplatesTest")
_feature("成效统计、反馈与可见范围", "T01 T06 K03 I01 U01",
         ui="ImpactPages.vue ImpactPanel.vue ImpactSample.vue impact.ts", tests="teamImpact",
         team="TeamImpact", java_tests="teamops/TeamImpactTest")

_feature("本机自动连接、工号核验与权限复用", "P01 T01 T04 A03 S01 S02 S03 R02 U01",
         ui="DesktopWelcome.vue DesktopAccounts.vue DesktopDevicePanel.vue desktopDiscovery.ts desktopPairing.ts",
         tests="desktopAccounts desktopPairing desktopDiscovery desktopAccountScope",
         files="scripts/verify-desktop-welcome.py local-agent/discovery.go local-agent/discovery_test.go "
               "local-agent/desktop_start_test.go local-agent/account.go")
_feature("助手升级确认、任务中断与恢复", "P01 A03 S01 S02 S03 R02 U01",
         ui="DesktopUpdateBadge.vue DesktopUpdateNotice.vue DesktopUpdateStatus.vue desktopUpdate.ts "
            "desktopUpdateTracker.ts", tests="desktopUpdate desktopUpdateNotice",
         team="TeamDeviceUpdate TeamDeviceCheck TeamDevicePackages", java_tests="teamops/TeamDeviceUpdateTest",
         files="local-agent/update.go local-agent/update_commit.go local-agent/update_commit_windows.go "
               "local-agent/update_consent_display_test.go local-agent/update_display.go local-agent/update_other.go "
               "local-agent/update_status.go local-agent/update_test.go local-agent/update_tray_windows.go "
               "local-agent/update_windows.go local-agent/maintenance.go local-agent/maintenance_test.go "
               "worker-python/tests/test_desktop_update.py")
_feature("设备提醒许可、离线补发与去重", "P01 P04 S01 S02 S03 R02 U01",
         team="DesktopNotifications", ui="DesktopNotifications.vue", java_tests="teamops/DesktopNotificationsTest",
         files="local-agent/notifications.go local-agent/notifications_darwin.go local-agent/notifications_linux.go "
               "local-agent/notifications_windows.go local-agent/notifications_test.go")
_feature("本机浏览器与人工接管", "P01 A03 S01 S02 S03 R02 U01",
         team="BrowserJourney CrewDesktop", assistant="CrewWebSteps",
         java_tests="teamops/BrowserJourneyTest teamops/CrewDesktopTest assistant/CrewWebStepsTest",
         files="local-agent/browser.go local-agent/browser_test.go local-agent/browser_unix.go "
               "local-agent/browser_windows.go local-agent/browser_windows_test.go worker-python/app/browser_desktop.py")


# A few checks are also imported as fixtures by other suites. Shared setup
# in handoff/enterprise and the full PostgreSQL suite spans the whole matrix.
_feature("多组验收共用的脚本或回归入口", " ".join(CASES),
         files="scripts/verify-teamops-handoff.py scripts/verify-teamops-enterprise.py "
               "scripts/verify-teamops-postgres.py")
_feature("首页与起草共用的测试环境", "P01 P02 P03 P04 P05 P06 P07 T04 A01 A03 U01",
         files="scripts/verify-workbench-quickstart.py")
_feature("设备连接、登录和会议检查", "P01 T01 M01 M02 M03 M04 S01 S02 S03",
         files="scripts/verify-teamops-device.py")
_feature("成员、执行与画布检查", "A01 A03 P05 P07", files="scripts/verify-agent-crew.py")
_feature("会议、连接器和升级检查", "P01 M01 M03 M04 M05 A03 S01 S02 S03",
         files="scripts/verify-teamops-meeting-actions.py")
_feature("网页实际加载的版本核验", "P01 T01 T06 U01",
         files="scripts/verify-workbench-assets.py scripts/tests/test_workbench_assets.py")
_feature("首页、协调与分工检查", "P01 P02 T01 T03 T04 T05 T06 M01 M03 U01",
         files="scripts/verify-teamops-workload.py scripts/verify-teamops-workload-entry.py scripts/verify-teamops-day.py")
_feature("角色入口、项目查询与个人接续", "P01 P02 T01 T02 T06 A04 S01 U01",
         files="scripts/verify-teamops-project-questions.py")
_feature("团队任务认领、更新和验收", "T01 T03 T04 T06 S02 U01",
         files="scripts/verify-teamops-lifecycle.py")
_feature("团队快捷查找、范围切换与周报", "T01 T02 T03 T04 T06 M02 A04 U01",
         files="scripts/verify-teamops-shortcuts.py")

# Include every scenario referencing the script, regardless of invocation variant.
for _case, _commands in SCRIPTS.items():
    for _command in _commands:
        _path = _command.split()[0]
        _ids, _reason = _RULES.get(_path, (set(), "对应验收脚本变更"))
        _RULES[_path] = (_ids | {_case}, _reason)


def classify(path: str) -> tuple[set[str], str]:
    """Return direct impact only, with a fresh set for each call."""
    if path == "README.md" or re.fullmatch(
            r"docs/(?:[^/\\\x00-\x1f\ud800-\udfff]+\.md|workbench-review/[\w-]+\.png)", path):
        return set(), "仅说明文档或工作台截图"
    if path in _RULES:
        ids, reason = _RULES[path]
        return ids.copy(), reason
    return set(CASES), "共享基础设施、关键契约或未审查路径，需全量回归"


# Follow producers to consumers, never back from generic checks (e.g. U01)
# to every feature they exercise. Keep a specific reason for every edge.
_DEPENDENCIES = (
    ("P01", "S01", "配对和重登需保持授权隔离"),
    ("P02 P03 P05", "P06", "资料、起草和偏好会改变自检依据"),
    ("P03", "P04", "批量任务依赖逐份资料的解析与覆盖"),
    ("P04 P06", "P07", "后台结果和修订稿需能重开及导出"),
    ("T02", "T04", "工单去重和回写依赖项目映射"),
    ("M01 M02 M04", "M03", "周期运行依赖场次、绑定和有效指令"),
    ("M03", "T03", "会后行动项进入交办与拆分"),
    ("M03", "M05", "发布的纪要版本决定发信正文和附件"),
    ("M03", "R02", "多副本不得重复处理同一场次"),
    ("T03 T05 A02", "T04", "交办、转派和委派结果回到员工待办与验收"),
    ("T04", "T06", "进展和阻塞改变主管简报"),
    ("A01", "A02", "成员能力决定自动匹配与授权范围"),
    ("A02", "A03", "委派后实际调用工具并生成成果"),
    ("A03", "P07", "跨系统成果需逐份打开和核对"),
    ("K01", "K02", "个人流程提交后进入团队审核"),
    ("K02", "K03", "发布、换版和撤回影响可用副本与引用"),
    ("T04 A02 K02", "I01", "验收、退回和复用影响成效对账"),
    ("T03 T05 M05 A03 K02", "S02", "核对写入目标、身份和确认范围"),
    ("S02 T04", "S03", "核对回执、断线恢复和重复提交"),
)


def downstream(direct: set[str]) -> dict[str, str]:
    """Collect transitive consumers, keeping one auditable parent per new case."""
    affected = {}
    reached = set(direct)
    while True:
        before = len(reached)
        for sources, target, reason in _DEPENDENCIES:
            if target in reached:
                continue
            for parent in sources.split():
                if parent in reached:
                    affected[target] = f"{parent} 关联验证，{reason}"
                    reached.add(target)
                    break
        if len(reached) == before:
            return affected
