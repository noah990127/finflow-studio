Unicode True
RequestExecutionLevel user
ManifestDPIAware true
SetCompressor zlib
SetDatablockOptimize off
CRCCheck force
Name "Databuddy 桌面助手"
OutFile "databuddy-local-agent-windows-amd64.exe"
InstallDir "$LOCALAPPDATA\Databuddy\Desktop"
!include "MUI2.nsh"
!include "LogicLib.nsh"
!include "x64.nsh"
!include "WinVer.nsh"
!define UNKEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\DatabuddyDesktop"
!define MUI_ABORTWARNING
!define MUI_WELCOMEPAGE_TITLE "安装 Databuddy 桌面助手"
!define MUI_WELCOMEPAGE_TEXT "已包含独立的 Python 和 Chromium，无需管理员权限。安装时会在本机检查浏览器，不访问业务网站。$\r$\n$\r$\n安装前请结束正在进行的助手任务。首次启动后，在工作台核对设备并选择需要的权限。"
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_INSTFILES
!define MUI_FINISHPAGE_RUN "$INSTDIR\app\local-agent.exe"
!define MUI_FINISHPAGE_RUN_PARAMETERS "start"
!define MUI_FINISHPAGE_RUN_TEXT "启动助手，连接工作台"
!define MUI_FINISHPAGE_TEXT "安装完成。以后可从开始菜单打开助手或调整设置。首次配对时输入 YES 同意登录电脑后自动运行。"
!insertmacro MUI_PAGE_FINISH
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
Var backup
Section "Desktop"
  SetOutPath "$INSTDIR"
  IfFileExists "$INSTDIR\app\*.*" 0 fresh
  IfFileExists "$INSTDIR\app\databuddy.desktop" fresh
  MessageBox MB_OK|MB_ICONSTOP "安装目录已有其他文件，已停止安装。" /SD IDOK
  Abort
fresh:
  GetTempFileName $stage "$INSTDIR"
  IfErrors failed
  Delete "$stage"
  CreateDirectory "$stage"
  IfErrors failed
  SetOutPath "$stage"
  File /r "payload\*.*"
  IfErrors failed
  DetailPrint "正在验证本机 Python、浏览器和自动化组件…"
  nsExec::ExecToStack /TIMEOUT=90000 '"$stage\python\python.exe" -I -B "$stage\check_runtime.py"'
  Pop $0
  Pop $1
  StrCmp $0 "0" verified
  SetOutPath "$INSTDIR"
  RMDir /r "$stage"
  MessageBox MB_OK|MB_ICONSTOP "内置浏览器检查未通过（$0）。请使用普通用户登录电脑，检查系统版本、磁盘空间和终端安全策略。原安装未替换。" /SD IDOK
  Abort
verified:
  SetOutPath "$INSTDIR"
  nsExec::ExecToStack /TIMEOUT=20000 '"$stage\local-agent.exe" pause'
  Pop $0
  Pop $1
  StrCmp $0 "0" 0 failed
  StrCpy $backup ""
  IfFileExists "$INSTDIR\app\databuddy.desktop" 0 swap
  GetTempFileName $backup "$INSTDIR"
  IfErrors failed
  Delete "$backup"
  Rename "$INSTDIR\app" "$backup"
  IfErrors failed
swap:
  Rename "$stage" "$INSTDIR\app"
  IfErrors restore
  nsExec::ExecToStack /TIMEOUT=30000 '"$INSTDIR\app\local-agent.exe" refresh-embedded'
  Pop $0
  Pop $1
  StrCmp $0 "0" installed
  Rename "$INSTDIR\app" "$stage"
restore:
  StrCmp $backup "" failed
  Rename "$backup" "$INSTDIR\app"
failed:
  SetOutPath "$INSTDIR"
  StrCmp $stage "" +2
  RMDir /r "$stage"
  MessageBox MB_OK|MB_ICONSTOP "安装未完成。请退出助手和独立浏览器，核对工作台地址和可用磁盘空间，然后重试。" /SD IDOK
  Abort
installed:
  StrCmp $backup "" +2
  RMDir /r "$backup"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  SetOutPath "$INSTDIR\app"
  CreateShortcut "$SMPROGRAMS\Databuddy 桌面助手.lnk" "$INSTDIR\app\local-agent.exe" "start"
  CreateShortcut "$SMPROGRAMS\Databuddy 助手设置.lnk" "$INSTDIR\app\local-agent.exe" "settings"
  WriteRegStr HKCU "${UNKEY}" "DisplayName" "Databuddy 桌面助手"
  WriteRegStr HKCU "${UNKEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNKEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "${UNKEY}" "DisplayIcon" "$INSTDIR\app\local-agent.exe"
  WriteRegDWORD HKCU "${UNKEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNKEY}" "NoRepair" 1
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
  RMDir /r "$INSTDIR\app"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
