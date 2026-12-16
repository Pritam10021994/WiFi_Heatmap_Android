@echo off
cd /d "%~dp0"
set PYTHONIOENCODING=utf-8
set PY=python
where python >nul 2>nul || set PY=py
if not exist lab.json (
  %PY% mesh_hub.py --init
  echo Fill in IP, user and password of ONT, M1, M2, M3 in lab.json, save it, then run this file again.
  notepad lab.json
  pause
  exit /b
)
%PY% -m pip install --quiet "paramiko>=3.4,<4"
start "" cmd /c "timeout /t 4 >nul & start http://localhost:8080/"
%PY% mesh_hub.py
pause
