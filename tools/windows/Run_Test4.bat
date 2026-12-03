@echo off
rem Test Case 4 - ONT boot-up cycle. Asks how many boot-ups to capture, then watches every ONT power cycle
rem made by your PDU power script (this script never touches the ONT power).
net session >nul 2>&1
if %errorlevel% neq 0 (
  if "%~1"=="" (powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs") else (powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -ArgumentList '%*' -Verb RunAs")
  exit /b
)
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0ONT_Bootup_Test.ps1" %*
pause
