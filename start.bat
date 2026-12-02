@echo off
rem BookSync: sets itself up the first time, then runs until this window is closed.
rem Optional, set before starting:  BOOKSYNC_PORT=8770  (if 8765 is taken)
rem                                 BOOKSYNC_MODEL=small (a lighter Whisper model)
setlocal
cd /d "%~dp0"
title BookSync
set PYTHONIOENCODING=utf-8
set HF_HUB_DISABLE_SYMLINKS_WARNING=1
if not defined BOOKSYNC_PORT set BOOKSYNC_PORT=8765

if exist ".venv\installed.ok" goto run

rem ---- first run: find Python, then install what BookSync needs into this folder
set "PY="
for %%V in (3.12 3.13 3.11 3.10) do if not defined PY (py -%%V -c "" >nul 2>&1 && set "PY=py -%%V")
if not defined PY (python -c "import sys; sys.exit(0 if sys.version_info >= (3, 10) else 1)" >nul 2>&1 && set "PY=python")
if not defined PY goto nopython

echo.
echo  First run: setting up BookSync in this folder.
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
echo  BookSync is running. Keep this window open; close it to stop BookSync.
echo  Library page on this PC:  http://127.0.0.1:%BOOKSYNC_PORT%
echo.
if not defined BOOKSYNC_NO_BROWSER start "" http://127.0.0.1:%BOOKSYNC_PORT%
".venv\Scripts\python.exe" -m uvicorn app.server:app --host 0.0.0.0 --port %BOOKSYNC_PORT%
echo.
echo  BookSync has stopped. If you did not close it yourself, another BookSync
echo  window may already be open, or another program is using port %BOOKSYNC_PORT%.
pause
exit /b 1

:nopython
echo.
echo  BookSync needs Python, which is free, and it is not on this PC yet.
echo.
echo   1. Open https://www.python.org/downloads/windows/ and install
echo      Python 3.12 (the "Windows installer (64-bit)").
echo      Tick "Add python.exe to PATH" on its first screen.
echo   2. Double-click start.bat again.
echo.
echo  Or, in a Command Prompt:  winget install Python.Python.3.12
echo.
pause
exit /b 1

:failed
echo.
echo  Setup did not finish. The lines above say why.
echo   - No internet, or it dropped: check the connection and run start.bat again.
echo   - "No matching distribution found": this Python is too new or too old.
echo     Install Python 3.12 from https://www.python.org/downloads/windows/
echo     and run start.bat again.
echo.
pause
exit /b 1
