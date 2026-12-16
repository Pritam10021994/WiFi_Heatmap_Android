@echo off
cd /d "%~dp0"
set PYTHONIOENCODING=utf-8
set PY=python
where python >nul 2>nul || set PY=py
echo Starting the Test 6 hub in DEMO mode (no SSH needed).
echo The web map opens at http://localhost:8080/ in a few seconds. Press Ctrl+C here to stop.
start "" cmd /c "timeout /t 3 >nul & start http://localhost:8080/"
%PY% mesh_hub.py --demo
pause
