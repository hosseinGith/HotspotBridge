@echo off
cd /d "%~dp0"

if not exist ".venv\Scripts\python.exe" (
    echo Creating Python virtual environment...
    python -m venv .venv
    if errorlevel 1 (
        echo Failed to create venv. Make sure Python 3.10+ is installed and in PATH.
        pause
        exit /b 1
    )
    echo Installing requirements...
    .venv\Scripts\pip install -r requirements.txt
)

start "" .venv\Scripts\pythonw.exe main.py

