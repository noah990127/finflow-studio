@echo off
setlocal EnableExtensions DisableDelayedExpansion
"%~dp0local-agent.exe" settings
if errorlevel 1 (
    pause
    exit /b 1
)
pause
exit /b 0
