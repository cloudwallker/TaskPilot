@echo off
setlocal DisableDelayedExpansion
chcp 65001 >nul
call "%~dp0运行工作台.cmd" --ollama --port 0 %*
exit /b %errorlevel%
