Unicode True
RequestExecutionLevel user
ManifestDPIAware true
SetCompressor zlib
OutFile "databuddy-local-agent-windows-amd64.exe"
!ifdef UPDATE
VIProductVersion "1.0.0.0"
VIAddVersionKey /LANG=1033 "DatabuddyUpdate" "${UPDATE}"
VIAddVersionKey /LANG=1033 "FileVersion" "${VERSION}"
VIAddVersionKey /LANG=1033 "FileDescription" "Databuddy Desktop"
VIAddVersionKey /LANG=1033 "LegalCopyright" "Databuddy"
!define STAMP_ARGS ' --installer "$EXEPATH"'
!else
!define STAMP_ARGS ""
!endif
SetDatablockOptimize off
CRCCheck force
Name "Databuddy 桌面助手 标准版"
InstallDir "$LOCALAPPDATA\Databuddy\Desktop"
!include "MUI2.nsh"
!include "LogicLib.nsh"
!include "x64.nsh"
!include "WinVer.nsh"
!define UNKEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\DatabuddyDesktop"
AutoCloseWindow true
ShowInstDetails show
!insertmacro MUI_PAGE_INSTFILES
!define MUI_UNCONFIRMPAGE_TEXT_TOP "卸载将停止桌面助手，取消登录自启并清除本机设备凭据。个人浏览器资料、会议文件及企业配置将保留。请另行在工作台撤销设备。"
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"

!macro LockInstaller
  SetShellVarContext current
  StrCpy $INSTDIR "$LOCALAPPDATA\Databuddy\Desktop"
  System::Call 'kernel32::CreateMutexW(p 0, i 0, w "Local\DatabuddyDesktopSetup") p .r0 ?e'
  Pop $1
  ${If} $1 = 183
  ${OrIf} $0 = 0
    SetErrorLevel 20
    Abort
  ${EndIf}
!macroend

Function .onInit
  !insertmacro LockInstaller
  ${IfNot} ${RunningX64}
  ${OrIfNot} ${AtLeastWin10}
    MessageBox MB_OK|MB_ICONSTOP "需要 Windows 10 或更高版本的 64 位系统。" /SD IDOK
    Abort
  ${EndIf}
FunctionEnd
Function un.onInit
  !insertmacro LockInstaller
FunctionEnd

Var stage
Var consent
Var paired
Var result
Var issue

; Fixed ASCII phases only. No filenames, account data or installer output.
!macro Phase code
  ClearErrors
  FileOpen $8 "$INSTDIR\setup-status.txt" w
  IfErrors +3
  FileWrite $8 "${code}$\r$\n"
  FileClose $8
  ClearErrors
!macroend

Section "Desktop"
  StrCpy $stage ""
  StrCpy $paired 0
  StrCpy $consent "unattended"
  StrCpy $result 1
  StrCpy $issue "无法准备安装目录。请检查当前账号的写入权限和磁盘空间。"
  ClearErrors
  SetOutPath "$INSTDIR"
  IfErrors failed
  !insertmacro Phase "PREPARING"
  IfFileExists "$INSTDIR\app\*.*" checkMarker
  IfFileExists "$APPDATA\Databuddy\local-agent\device.dat" existing fresh
checkMarker:
  IfFileExists "$INSTDIR\app\databuddy.desktop" existing
  StrCpy $issue "安装目录中有其他文件。为保护现有数据，没有覆盖。"
  Goto failed
existing:
  IfSilent fresh
  MessageBox MB_YESNO|MB_DEFBUTTON2|MB_ICONQUESTION "现在更新桌面助手吗？安装包校验通过后会结束本机助手任务并重启助手。未保存的工作可能丢失，已经提交的操作不会撤销。" IDYES approve
  !insertmacro Phase "DECLINED"
  SetErrorLevel 0
  Goto finished
approve:
  StrCpy $consent "confirmed"
fresh:
  ClearErrors
  GetTempFileName $stage "$INSTDIR"
  IfErrors failed
  ClearErrors
  Delete "$stage"
  IfErrors failed
  CreateDirectory "$stage"
  IfErrors failed
  SetOutPath "$stage"
  IfErrors failed
  File /r "payload\*.*"
  IfErrors failed
  ; Neither NSIS nor a child can keep stage or app as its working directory.
  SetOutPath "$INSTDIR"
  !insertmacro Phase "CHECKING"
  DetailPrint "正在验证本机 Python、浏览器和自动化组件…"
  nsExec::ExecToStack /TIMEOUT=180000 '"$stage\python\python.exe" -I -B "$stage\check_runtime.py"${STAMP_ARGS}'
  Pop $0
  Pop $1
  StrCmp $0 "0" verified
  StrCpy $result 27
  StrCpy $issue "内置浏览器检查未通过（$0）。请检查 Windows 版本、可用磁盘空间与终端安全策略。原安装未替换。"
  StrCmp $0 4 0 failed
  StrCpy $issue "Windows 无法隔离或释放助手专用浏览器进程。请联系管理员核对终端策略。原安装未替换。"
  Goto failed
verified:
  InitPluginsDir
  ClearErrors
  ; Copy to an exact private filename, without shell UI or overwrite.
  System::Call 'kernel32::CopyFileW(w "$stage\local-agent.exe", w "$PLUGINSDIR\commit.exe", i 1) i .r0'
  StrCmp $0 "0" failed
  !insertmacro Phase "INSTALLING"
  DetailPrint "正在准备切换版本，无需手动关闭助手或浏览器。"
!ifdef UPDATE
  ReadEnvStr $0 "DATABUDDY_AUTO_UPDATE"
  ClearErrors
  StrCmp $0 "1" auto
  StrCmp "$EXEFILE" "studio-update.exe" failed manual
auto:
  StrCmp "$EXEFILE" "studio-update.exe" 0 failed
  IfSilent 0 failed
  StrCpy $paired 1
  nsExec::ExecToStack '"$PLUGINSDIR\commit.exe" commit-update "$stage" "$EXEDIR"'
  Goto committed
manual:
!endif
  ; No nsExec timeout here. Killing a transaction while renaming would strand
  ; the old runtime. The detached helper owns the shutdown and file wait budgets.
  nsExec::ExecToStack '"$PLUGINSDIR\commit.exe" commit-install "$stage" "$consent"'
!ifdef UPDATE
committed:
!endif
  Pop $0
  Pop $1
  StrCmp $0 "0" installed
  StrCmp $0 "10" paired
  StrCpy $issue "安装包或本机程序校验失败，未确认更新。请联系管理员检查企业发行包。"
  StrCmp $0 "21" busy
  StrCmp $0 "22" locked
  StrCmp $0 "23" profile
  StrCmp $0 "24" launch
  StrCmp $0 "25" consentRequired
  StrCmp $0 "26" recovery failed
busy:
  StrCpy $result 21
  StrCpy $issue "助手仍在退出，或正在处理登录与配对。未切换版本，原助手可能已暂停。"
  Goto failed
locked:
  StrCpy $result 22
  StrCpy $issue "程序目录仍被其他程序占用，或 Windows 拒绝写入。没有强制关闭任何应用。请由管理员查看安装状态与终端策略。"
  Goto failed
profile:
  StrCpy $result 23
  StrCpy $issue "当前配对与这个工作台、账号或企业配置不匹配。保留了已有配对，请管理员核对安装包。"
  Goto failed
launch:
  StrCpy $result 24
  StrCpy $issue "未能确认后台助手运行。请查看工作台设备状态和安装记录。"
  Goto failed
consentRequired:
  StrCpy $result 25
  StrCpy $issue "已配对的助手需要本人确认才会更新。请通过工作台、助手托盘或双击安装包确认本次更新。"
  Goto failed
recovery:
  StrCpy $result 26
  StrCpy $issue "Windows 阻止了版本恢复。恢复目录已保留，请管理员核对。不要清除配对或删除安装目录。"
failed:
  SetOutPath "$INSTDIR"
  ${If} $result = 21
    !insertmacro Phase "BUSY"
  ${ElseIf} $result = 22
    !insertmacro Phase "FILES_BUSY"
  ${ElseIf} $result = 23
    !insertmacro Phase "PROFILE"
  ${ElseIf} $result = 24
    !insertmacro Phase "START_FAILED"
  ${ElseIf} $result = 25
    !insertmacro Phase "CONSENT_REQUIRED"
  ${ElseIf} $result = 26
    !insertmacro Phase "RECOVERY"
  ${ElseIf} $result = 27
    !insertmacro Phase "CHECK_FAILED"
  ${Else}
    !insertmacro Phase "FAILED"
  ${EndIf}
  StrCmp $stage "" +2
  RMDir /r "$stage"
  DetailPrint "$issue"
  MessageBox MB_OK|MB_ICONSTOP "$issue" /SD IDOK
  SetErrorLevel $result
  Abort
paired:
  StrCpy $paired 1
installed:
  ClearErrors
  WriteUninstaller "$INSTDIR\Uninstall.exe"
!ifdef UPDATE
  ; Launch only the pinned enterprise console. No token or origin in the URI.
  WriteRegStr HKCU "Software\Classes\databuddy-assistant" "" "URL:Databuddy Desktop"
  WriteRegStr HKCU "Software\Classes\databuddy-assistant" "URL Protocol" ""
  WriteRegStr HKCU "Software\Classes\databuddy-assistant\shell\open\command" "" '"$INSTDIR\app\local-agent.exe" open-link "%1"'
!else
  DeleteRegKey HKCU "Software\Classes\databuddy-assistant"
!endif
  SetOutPath "$INSTDIR"
  CreateShortcut "$SMPROGRAMS\Databuddy 桌面助手.lnk" "$INSTDIR\app\local-agent.exe" "start"
  CreateShortcut "$SMPROGRAMS\Databuddy 助手设置.lnk" "$INSTDIR\app\local-agent.exe" "settings"
  WriteRegStr HKCU "${UNKEY}" "DisplayName" "Databuddy 桌面助手 标准版"
  WriteRegStr HKCU "${UNKEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNKEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "${UNKEY}" "DisplayIcon" "$INSTDIR\app\local-agent.exe"
  WriteRegDWORD HKCU "${UNKEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNKEY}" "NoRepair" 1
  !insertmacro Phase "INSTALLED"
  SetErrorLevel 0
  IfSilent finished
  StrCmp $paired 1 finished
  Exec '"$INSTDIR\app\local-agent.exe" start'
finished:
SectionEnd

Section "Uninstall"
  IfFileExists "$INSTDIR\app\databuddy.desktop" +2
  Abort
  nsExec::ExecToStack /TIMEOUT=20000 '"$INSTDIR\app\local-agent.exe" forget'
  Pop $0
  Pop $1
  StrCmp $0 "0" +3
  MessageBox MB_OK|MB_ICONSTOP "请先退出助手，再重试卸载。" /SD IDOK
  Abort
  Delete "$SMPROGRAMS\Databuddy 桌面助手.lnk"
  Delete "$SMPROGRAMS\Databuddy 助手设置.lnk"
  DeleteRegKey HKCU "${UNKEY}"
  DeleteRegKey HKCU "Software\Classes\databuddy-assistant"
  RMDir /r "$INSTDIR\app"
  Delete "$INSTDIR\setup-status.txt"
  Delete "$INSTDIR\last-update-attempt"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
