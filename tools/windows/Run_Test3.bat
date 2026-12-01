@echo off
rem Test Case 3 - Wi-Fi Connect-Disconnect (Windows laptop). Double-click to run.
rem Asks for admin rights, then runs WiFi_ConnDisc_Test.ps1 (interactive when started without options).
rem Options example:  Run_Test3.bat -Iterations 50 -OffSeconds 10 -OntModel HG8145X6 -Capture
net session >nul 2>&1
if %errorlevel% neq 0 (
    if "%~1"=="" (
        powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
    ) else (
        powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -ArgumentList '%*' -Verb RunAs"
    )
    exit /b
)
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0WiFi_ConnDisc_Test.ps1" %*
echo.
pause
