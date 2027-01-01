@echo off
setlocal
title FamilyGuard Relay Server
cd /d "%~dp0"

set "CFG=%~dp0relay_config.json"
set "SCRIPT=%~dp0relay_server.py"

if not exist "%SCRIPT%" (
    echo [ERROR] relay_server.py not found in %~dp0
    pause
    exit /b 1
)

echo ============================================================
echo   FamilyGuard Relay Server
echo   Config: %CFG%
echo   First run auto-creates config with a random secure token.
echo   Press Ctrl+C to stop. Do not close this window while using.
echo ============================================================

py -3 --version >nul 2>&1
if %errorlevel%==0 (
    py -3 "%SCRIPT%" --config "%CFG%" %*
) else (
    python --version >nul 2>&1
    if %errorlevel%==0 (
        python "%SCRIPT%" --config "%CFG%" %*
    ) else (
        echo [ERROR] Python 3.10+ not found. Install Python and enable "Add to PATH".
        pause
        exit /b 1
    )
)

set "RC=%errorlevel%"
if not "%RC%"=="0" (
    echo.
    echo [FamilyGuard Relay] Server exited with error code %RC%.
    pause
)
exit /b %RC%
