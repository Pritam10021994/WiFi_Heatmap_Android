@echo off
rem ONT WiFi Heatmap - Test 5: start a Wi-Fi log ON THE PHONE (no READ_LOGS grant needed).
rem logcat runs on the phone as the adb shell user, so it can read the logs even when the phone maker
rem blocks "pm grant" (OnePlus / OPPO / Realme / Xiaomi). It keeps running after you unplug the cable.
setlocal
where adb >nul 2>&1 || (echo adb.exe not found - install Android platform-tools and add it to PATH & pause & exit /b 1)
adb get-state >nul 2>&1 || (echo No phone found - connect USB, allow USB debugging, then retry & pause & exit /b 1)
for /f "delims=" %%m in ('adb shell getprop ro.product.model') do set MODEL=%%m
echo Phone: %MODEL%
adb shell pkill -f ux_wifi.log >nul 2>&1
rem bigger log buffers so nothing is lost between lines (ignored if the phone refuses)
adb logcat -G 16M >nul 2>&1
adb shell rm -f /sdcard/Download/ux_wifi.log
adb shell "setsid nohup logcat -b main,system,events,radio,crash -v threadtime -f /sdcard/Download/ux_wifi.log </dev/null >/dev/null 2>&1 &"
timeout /t 3 >nul
adb shell "ls -l /sdcard/Download/ux_wifi.log" || (echo Logging did not start on the phone. & pause & exit /b 1)
echo.
echo  Phone is logging Wi-Fi to Download/ux_wifi.log
echo  1. Unplug the phone if you want to walk around - logging continues.
echo  2. Run Test 5 in the app (start the call, steer, STOP).
echo  3. Plug back in and run Phone_WiFi_Log_Stop.bat
echo  Tip: Developer options - "Enable Wi-Fi verbose logging" adds 802.11k/v/r detail.
echo.
pause
