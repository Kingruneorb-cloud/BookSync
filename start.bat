@echo off
rem BookSync launcher: sets up Python packages on first run, then opens the app.
cd /d "%~dp0"
set PYTHONIOENCODING=utf-8
set HF_HUB_DISABLE_SYMLINKS_WARNING=1
if not exist ".venv\Scripts\python.exe" (
  echo First run: installing packages ^(a few minutes^)...
  py -3.12 -m venv .venv || python -m venv .venv
  ".venv\Scripts\python.exe" -m pip install --upgrade pip
  ".venv\Scripts\python.exe" -m pip install -r requirements.txt
)
start "" http://127.0.0.1:8765
".venv\Scripts\python.exe" -m uvicorn app.server:app --host 0.0.0.0 --port 8765
pause
