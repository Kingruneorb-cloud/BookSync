@echo off
rem BookSync worker: this PC transcribes audiobooks for the BookSync server on another machine.
rem Settings (the server's address and pairing code) are in worker.json next to this file.
rem Optional, set before starting:  BOOKSYNC_MODEL=small (a lighter Whisper model)
setlocal
cd /d "%~dp0"
title BookSync worker
set PYTHONIOENCODING=utf-8
set HF_HUB_DISABLE_SYMLINKS_WARNING=1

if exist "worker.json" goto setup
copy /y "worker.example.json" "worker.json" >nul
echo.
echo  First, tell this PC where your BookSync server is.
echo.
echo  Notepad is opening worker.json. Put in the server's address and its
echo  pairing code (the server's install script prints both), save, close
echo  Notepad, then double-click start-worker.bat again.
echo.
start "" notepad "worker.json"
pause
exit /b 1

:setup
if exist ".venv\installed.ok" goto run

rem ---- first run: find Python, then install what the worker needs into this folder
set "PY="
for %%V in (3.12 3.13 3.11 3.10) do if not defined PY (py -%%V -c "" >nul 2>&1 && set "PY=py -%%V")
if not defined PY (python -c "import sys; sys.exit(0 if sys.version_info >= (3, 10) else 1)" >nul 2>&1 && set "PY=python")
if not defined PY goto nopython

echo.
echo  First run: setting up the BookSync worker in this folder.
echo  This downloads about 1.5 GB of packages and can take 5 to 15 minutes.
echo  Nothing is installed outside this folder.
echo.
if exist ".venv" rmdir /s /q ".venv"
%PY% -m venv .venv || goto failed
".venv\Scripts\python.exe" -m pip install --upgrade pip
".venv\Scripts\python.exe" -m pip install -r requirements.txt || goto failed
echo ok> ".venv\installed.ok"

:run
echo.
echo  The BookSync worker is running. Keep this window open; close it to stop.
echo  It transcribes whatever the server has waiting, whenever this PC is on.
echo.
".venv\Scripts\python.exe" -m app.worker %*
echo.
echo  The worker has stopped. The lines above say why.
pause
exit /b 1

:nopython
echo.
echo  The worker needs Python, which is free, and it is not on this PC yet.
echo.
echo   1. Open https://www.python.org/downloads/windows/ and install
echo      Python 3.12 (the "Windows installer (64-bit)").
echo      Tick "Add python.exe to PATH" on its first screen.
echo   2. Double-click start-worker.bat again.
echo.
echo  Or, in a Command Prompt:  winget install Python.Python.3.12
echo.
pause
exit /b 1

:failed
echo.
echo  Setup did not finish. The lines above say why.
echo   - No internet, or it dropped: check the connection and run start-worker.bat again.
echo   - "No matching distribution found": this Python is too new or too old.
echo     Install Python 3.12 from https://www.python.org/downloads/windows/
echo     and run start-worker.bat again.
echo.
pause
exit /b 1
