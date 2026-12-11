@echo off
rem Drag-and-drop helper: Split_WiFi_Log.bat <wifi_log.txt> <Test3.csv>
if "%~2"=="" (
  echo Usage: Split_WiFi_Log.bat ^<wifi_log.txt^> ^<Test 3 CSV^>   [add -All to cut passed iterations too]
  pause & exit /b 1
)
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0Split_WiFi_Log.ps1" -Log "%~1" -Csv "%~2" %3 %4 %5
pause
