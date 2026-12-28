@echo off
rem Test 7 - WiFi Security Validation (Windows laptop). Double-click to run.
rem Asks for admin rights (adding/removing WLAN profiles + connecting needs it), then runs
rem WiFi_Security_Test.ps1. It will prompt for the lab SSID and the known-good control password.
rem Options example:  Run_WiFi_Security_Test.bat -Ssid "QA_LAB_ONT_5G" -RequirePmf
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
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0WiFi_Security_Test.ps1" %*
echo.
pause
