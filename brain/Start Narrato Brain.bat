@echo off
setlocal
title Narrato Brain
cd /d "%~dp0"

rem ---- find Python 3.10 - 3.13 ----
set "PY="
for %%V in (3.12 3.13 3.11 3.10) do (
  if not defined PY (
    py -%%V -c "import sys" >nul 2>&1 && set "PY=py -%%V"
  )
)
if not defined PY (
  python -c "import sys; sys.exit(0 if (3,10) <= sys.version_info[:2] <= (3,13) else 1)" >nul 2>&1 && set "PY=python"
)
if not defined PY (
  echo.
  echo  Python isn't installed yet. Installing Python 3.12 now...
  winget install -e --id Python.Python.3.12 --accept-package-agreements --accept-source-agreements
  echo.
  echo  Done. Close this window and double-click "Start Narrato Brain" again.
  pause
  exit /b 1
)

rem ---- one-time setup ----
if not exist ".venv\Scripts\python.exe" (
  echo  First run: setting things up. This takes a few minutes, only once.
  %PY% -m venv .venv || goto :fail
)
fc /b requirements.txt ".venv\installed.txt" >nul 2>&1
if errorlevel 1 (
  ".venv\Scripts\python.exe" -m pip install --upgrade pip >nul
  ".venv\Scripts\python.exe" -m pip install -r requirements.txt || goto :fail
  copy /y requirements.txt ".venv\installed.txt" >nul
)

".venv\Scripts\python.exe" -m narrato_brain %*
echo.
pause
exit /b 0

:fail
echo.
echo  Setup didn't finish. Check your internet connection and try again.
pause
exit /b 1
