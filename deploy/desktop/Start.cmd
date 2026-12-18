@echo off
setlocal EnableExtensions DisableDelayedExpansion
if defined DATABUDDY_DESKTOP_PYTHON (
    "%DATABUDDY_DESKTOP_PYTHON%" -I "%~dp0install.py"
) else (
    py -3.12 -I "%~dp0install.py"
)
if errorlevel 1 (
    pause
    exit /b 1
)
"%~dp0local-agent.exe" start
if errorlevel 1 (
    pause
    exit /b 1
)
pause
exit /b 0
