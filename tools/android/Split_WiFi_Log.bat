@echo off
setlocal
rem Split_WiFi_Log.bat  - double-click (asks for files), or drag the log + CSV onto it (any order)
set "LOG=" & set "CSV="
for %%F in (%1 %2) do (
  if /I "%%~xF"==".csv" (set "CSV=%%~fF") else if not "%%~F"=="" set "LOG=%%~fF"
)
if not defined LOG (
  echo.
  echo Tip: in Explorer, Shift + right-click the file ^> "Copy as path", then right-click here to paste.
  set /p "LOG=Wi-Fi log .txt file : "
)
if not defined CSV set /p "CSV=Test 3 CSV file     : "
set "LOG=%LOG:"=%" & set "CSV=%CSV:"=%"
if not exist "%LOG%" ( echo Log file not found: %LOG% & pause & exit /b 1 )
if not exist "%CSV%" ( echo CSV file not found: %CSV% & pause & exit /b 1 )
set "ALL="
set /p "ALL=Also cut PASSED iterations? (y/N) : "
set "EXTRA="
if /I "%ALL%"=="y" set "EXTRA=-All"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0Split_WiFi_Log.ps1" -Log "%LOG%" -Csv "%CSV%" %EXTRA%
echo.
pause
