@echo off
setlocal
rem Packet root cause for a finished Test 3 / Test 4 run.
rem Drag the run's result folder (the one with the .json and the pcap\ folder) onto this file, or double-click and paste the path.
set "RUN=%~1"
if not defined RUN (
  echo Result folders are in "%~dp0results". Tip: Shift + right-click the folder ^> "Copy as path", right-click here to paste.
  set /p "RUN=Test result folder : "
)
set "RUN=%RUN:"=%"
if not exist "%RUN%\" ( echo Folder not found: %RUN% & pause & exit /b 1 )
set "ALL="
set /p "ALL=Also analyse / cut PASSED iterations? (y/N) : "
set "EXTRA="
if /I "%ALL%"=="y" set "EXTRA=-All"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0PCAP_RootCause.ps1" -RunDir "%RUN%" %EXTRA%
echo.
pause
