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
Var slot
Var detail
Var candidate

; Only fixed slot names are legal. Never concatenate a path from a file.
; GetFileAttributesW rejects reparse points (0x400) and distinguishes
; a missing legacy selector from a selector which cannot be read.
!macro SlotFunctions prefix
Function ${prefix}ActiveSlot
  StrCpy $slot ""
  System::Call 'kernel32::GetFileAttributesW(w "$INSTDIR") i .r9'
  IntOp $9 $9 & 0x410
  StrCmp $9 16 0 done
  System::Call 'kernel32::GetFileAttributesW(w "$INSTDIR\active-slot.txt") i .r9 ?e'
  Pop $8
  ${If} $9 = -1
    StrCmp $8 2 legacy done
  ${EndIf}
  IntOp $9 $9 & 0x410
  StrCmp $9 0 0 done
  ClearErrors
  FileOpen $9 "$INSTDIR\active-slot.txt" r
  IfErrors done
  FileSeek $9 0 END $8
  FileSeek $9 0 SET
  FileRead $9 $7 6
  FileClose $9
  IfErrors done
  StrCmp $8 3 0 checkB
  StrCmpS $7 "app" legacy done
checkB:
  StrCmp $8 5 0 done
  StrCmpS $7 "app-b" 0 done
  StrCpy $slot "app-b"
  Return
legacy:
  StrCpy $slot "app"
done:
FunctionEnd

; A slot is owned only if both the directory and its exact marker are real.
; Require a regular console before executing it or removing this runtime.
Function ${prefix}CheckOwnedSlot
  StrCpy $candidate "$INSTDIR\$slot"
  Call ${prefix}CheckRuntime
FunctionEnd

Function ${prefix}CheckRuntime
  System::Call 'kernel32::GetFileAttributesW(w "$candidate") i .r9'
  IntOp $9 $9 & 0x410
  StrCmp $9 16 0 invalid
  System::Call 'kernel32::GetFileAttributesW(w "$candidate\databuddy.desktop") i .r9'
  IntOp $9 $9 & 0x410
  StrCmp $9 0 0 invalid
  System::Call 'kernel32::GetFileAttributesW(w "$candidate\local-agent.exe") i .r9'
  IntOp $9 $9 & 0x410
  StrCmp $9 0 0 invalid
  ClearErrors
  FileOpen $9 "$candidate\databuddy.desktop" r
  IfErrors invalid
  FileSeek $9 0 END $8
  FileSeek $9 0 SET
  FileRead $9 $7 64
  FileClose $9
  IfErrors invalid
  StrLen $6 $7
  StrCmp $6 $8 0 invalid
  StrCmpS $7 "Databuddy desktop x64$\r$\n" valid
  StrCmpS $7 "Databuddy desktop x64$\n" valid
  StrCmpS $7 "Databuddy desktop x64" valid
invalid:
  SetErrors
  Return
valid:
  ClearErrors
FunctionEnd
!macroend
!insertmacro SlotFunctions ""
!insertmacro SlotFunctions "un."

; Only accept a single known stage and a numeric error, never arbitrary output.
Function ReadCommitDetail
  StrCpy $detail ""
  System::Call 'shlwapi::StrSpnW(w r1, w "ABCDEFGHIJKLMNOPQRSTUVWXYZ_") i .r2'
  StrCpy $3 $1 $2
  StrCpy $4 $1 1 $2
  StrCmp $4 "/" 0 done
  IntOp $2 $2 + 1
  StrCpy $4 $1 "" $2
  StrLen $5 $4
  ${If} $5 < 1
  ${OrIf} $5 > 10
    Return
  ${EndIf}
  System::Call 'shlwapi::StrSpnW(w r4, w "0123456789") i .r2'
  StrCmp $2 $5 0 done
  StrCmpS $3 "PREPARE" valid
  StrCmpS $3 "VERIFY_STAGE" valid
  StrCmpS $3 "COPY_STAGE" valid
  StrCmpS $3 "WAIT_HELPER" valid
  StrCmpS $3 "BACKUP_LOGIN" valid
  StrCmpS $3 "MOVE_OLD" valid
  StrCmpS $3 "SWITCH_RUNTIME" valid
  StrCmpS $3 "SWITCH_SLOT" valid
  StrCmpS $3 "INSTALL_LOGIN" valid
  StrCmpS $3 "SAVE_PROFILE" valid
  StrCmpS $3 "RECOVERY" valid
  StrCmpS $3 "START_HELPER" valid done
valid:
  StrCpy $detail "$3/$4"
done:
FunctionEnd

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
  StrCpy $detail ""
  Call ActiveSlot
  StrCmp $slot "" badSlot
  Delete "$INSTDIR\setup-detail.txt"
  !insertmacro Phase "PREPARING"
  IfFileExists "$INSTDIR\$slot\*.*" checkMarker
  IfFileExists "$APPDATA\Databuddy\local-agent\device.dat" existing fresh
checkMarker:
  Call CheckOwnedSlot
  IfErrors badSlot existing
badSlot:
  StrCpy $result 31
  StrCpy $issue "无法核实助手安装目录或当前版本标记。请保留现有文件和配对，核对安装记录。"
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
  System::Call 'kernel32::CopyFileW(w "$stage\local-agent.exe", w "$PLUGINSDIR\commit.exe", i 1) i .r0 ?e'
  Pop $1
  ${If} $0 = 0
    StrCpy $detail "PREPARE/$1"
    StrCmp $1 5 accessDenied
    StrCmp $1 32 locked
    StrCmp $1 33 locked
    StrCmp $1 39 diskFull
    StrCmp $1 112 diskFull prepareFailed
  ${EndIf}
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
  Call ReadCommitDetail
  StrCpy $issue "安装包或本机程序校验失败，未确认更新。请联系管理员检查企业发行包。"
  StrCmp $0 "21" busy
  StrCmp $0 "22" locked
  StrCmp $0 "23" profile
  StrCmp $0 "24" launch
  StrCmp $0 "25" consentRequired
  StrCmp $0 "26" recovery
  StrCmp $0 "28" accessDenied
  StrCmp $0 "29" diskFull
  StrCmp $0 "30" exitTimeout
  StrCmp $0 "31" prepareFailed failed
busy:
  StrCpy $result 21
  StrCpy $issue "助手仍在退出，或正在处理登录与配对。未切换版本，原助手可能已暂停。"
  Goto failed
locked:
  StrCpy $result 22
  StrCpy $issue "安装文件持续被占用，未能切换版本。请保留配对，稍后重试。"
  Goto failed
accessDenied:
  StrCpy $result 28
  StrCpy $issue "Windows 拒绝访问安装文件。请联系管理员核查当前用户的写入权限和终端策略。"
  Goto failed
diskFull:
  StrCpy $result 29
  StrCpy $issue "磁盘空间不足。请释放系统盘空间后重试。"
  Goto failed
exitTimeout:
  StrCpy $result 30
  StrCpy $issue "等待原后台助手退出超时。请稍后重试，无需结束其他应用。"
  Goto failed
prepareFailed:
  StrCpy $result 31
  StrCpy $issue "无法完成版本切换准备。请保留安装目录和配对，核对安装记录。"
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
  ${ElseIf} $result = 28
    !insertmacro Phase "ACCESS_DENIED"
  ${ElseIf} $result = 29
    !insertmacro Phase "DISK_FULL"
  ${ElseIf} $result = 30
    !insertmacro Phase "EXIT_TIMEOUT"
  ${ElseIf} $result = 31
    !insertmacro Phase "PREPARE_FAILED"
  ${Else}
    !insertmacro Phase "FAILED"
  ${EndIf}
  ; Do not destroy a possible recovery copy after an incomplete rollback.
  ${If} $stage != ""
  ${AndIf} $result != 26
    RMDir /r "$stage"
  ${EndIf}
  ${If} $detail != ""
    ClearErrors
    FileOpen $8 "$INSTDIR\setup-detail.txt" w
    IfErrors +3
    FileWrite $8 "$detail$\r$\n"
    FileClose $8
    StrCpy $issue "$issue$\r$\n阶段与系统错误码  $detail"
  ${EndIf}
  StrCpy $issue "$issue$\r$\n安装返回码  $result"
  DetailPrint "$issue"
  MessageBox MB_OK|MB_ICONSTOP "$issue" /SD IDOK
  SetErrorLevel $result
  Abort
paired:
  StrCpy $paired 1
installed:
  ; A locked staging directory may have been copied, not renamed. Only
  ; reclaim the original private staging directory when it is still ours.
  ${If} $stage != ""
    StrCpy $candidate "$stage"
    Call CheckRuntime
    IfErrors +2
    RMDir /r "$stage"
  ${EndIf}
  ; A successful commit can select the other slot. Never launch stale code.
  StrCpy $stage ""
  Call ActiveSlot
  StrCmp $slot "" badSlot
  Call CheckOwnedSlot
  IfErrors badSlot
  ClearErrors
  WriteUninstaller "$INSTDIR\Uninstall.exe"
!ifdef UPDATE
  ; Launch only the pinned enterprise console. No token or origin in the URI.
  WriteRegStr HKCU "Software\Classes\databuddy-assistant" "" "URL:Databuddy Desktop"
  WriteRegStr HKCU "Software\Classes\databuddy-assistant" "URL Protocol" ""
  WriteRegStr HKCU "Software\Classes\databuddy-assistant\shell\open\command" "" '"$INSTDIR\$slot\local-agent.exe" open-link "%1"'
!else
  DeleteRegKey HKCU "Software\Classes\databuddy-assistant"
!endif
  SetOutPath "$INSTDIR"
  CreateShortcut "$SMPROGRAMS\Databuddy 桌面助手.lnk" "$INSTDIR\$slot\local-agent.exe" "start"
  CreateShortcut "$SMPROGRAMS\Databuddy 助手设置.lnk" "$INSTDIR\$slot\local-agent.exe" "settings"
  WriteRegStr HKCU "${UNKEY}" "DisplayName" "Databuddy 桌面助手 标准版"
  WriteRegStr HKCU "${UNKEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNKEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "${UNKEY}" "DisplayIcon" "$INSTDIR\$slot\local-agent.exe"
  WriteRegDWORD HKCU "${UNKEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNKEY}" "NoRepair" 1
  !insertmacro Phase "INSTALLED"
  SetErrorLevel 0
  IfSilent finished
  StrCmp $paired 1 finished
  Exec '"$INSTDIR\$slot\local-agent.exe" start'
finished:
SectionEnd

Section "Uninstall"
  Call un.ActiveSlot
  ${If} $slot == ""
    Abort
  ${EndIf}
  Call un.CheckOwnedSlot
  IfErrors 0 +2
  Abort
  nsExec::ExecToStack /TIMEOUT=20000 '"$INSTDIR\$slot\local-agent.exe" forget'
  Pop $0
  Pop $1
  StrCmp $0 "0" +3
  MessageBox MB_OK|MB_ICONSTOP "请先退出助手，再重试卸载。" /SD IDOK
  Abort
  Delete "$SMPROGRAMS\Databuddy 桌面助手.lnk"
  Delete "$SMPROGRAMS\Databuddy 助手设置.lnk"
  DeleteRegKey HKCU "${UNKEY}"
  DeleteRegKey HKCU "Software\Classes\databuddy-assistant"
  StrCpy $slot "app"
  Call un.CheckOwnedSlot
  IfErrors +2
  RMDir /r "$INSTDIR\app"
  ; A legacy single-slot install cannot own an app-b sibling.
  ${If} ${FileExists} "$INSTDIR\active-slot.txt"
    StrCpy $slot "app-b"
    Call un.CheckOwnedSlot
    IfErrors +2
    RMDir /r "$INSTDIR\app-b"
    Delete "$INSTDIR\active-slot.txt"
  ${EndIf}
  Delete "$INSTDIR\setup-detail.txt"
  Delete "$INSTDIR\setup-status.txt"
  Delete "$INSTDIR\last-update-attempt"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
