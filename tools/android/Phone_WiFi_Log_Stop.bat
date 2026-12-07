@echo off
rem ONT WiFi Heatmap - Test 5: stop the phone-side Wi-Fi log, keep a copy on the phone and pull one to this PC.
setlocal
where adb >nul 2>&1 || (echo adb.exe not found - install Android platform-tools and add it to PATH & pause & exit /b 1)
adb get-state >nul 2>&1 || (echo No phone found - connect USB, allow USB debugging, then retry & pause & exit /b 1)
adb shell pkill -f ux_wifi.log
for /f %%i in ('powershell -NoProfile -Command "Get-Date -Format yyyyMMdd_HHmmss"') do set TS=%%i
adb shell "ls /sdcard/Download/ux_wifi.log" >nul 2>&1 || (echo No /sdcard/Download/ux_wifi.log on the phone - was Phone_WiFi_Log_Start.bat run? & pause & exit /b 1)
adb shell mv /sdcard/Download/ux_wifi.log /sdcard/Download/ux_wifi_%TS%.log
adb pull /sdcard/Download/ux_wifi_%TS%.log "%~dp0ux_wifi_%TS%.log"
echo.
echo  Saved: %~dp0ux_wifi_%TS%.log
echo  On the phone: Download/ux_wifi_%TS%.log
echo  In the app: Test 5 - result card - "Add Wi-Fi log" - pick ux_wifi_%TS%.log
echo  (the report is rebuilt with the steering evidence: BTM / FT / deauth reason / roam)
echo.
pause
