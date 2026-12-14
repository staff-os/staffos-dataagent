@echo off
setlocal
cd /d "%~dp0"
if not exist target\staffos-dataagent.jar goto missing
if not exist web\dist\index.html goto missing
where docker >nul 2>&1
if errorlevel 1 goto linux
docker compose up -d --build --wait
if errorlevel 1 goto failed
echo StaffOS DataAgent default URL: http://127.0.0.1:21120/
exit /b 0
:linux
echo Starting Ubuntu Docker. Keep this window open while using DataAgent.
echo Default URL: http://127.0.0.1:21120/
wsl -d Ubuntu-24.04 -- bash deploy/start-wsl.sh
if errorlevel 1 goto failed
exit /b 0
:missing
echo Build the project first. See README.md.
:failed
pause
exit /b 1
