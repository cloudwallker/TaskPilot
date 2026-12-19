@echo off
setlocal DisableDelayedExpansion
chcp 65001 >nul
set "WORK_JAVA="
set "JAVA_TOOL_OPTIONS="
set "JDK_JAVA_OPTIONS="
set "_JAVA_OPTIONS="
set "CLASSPATH="
if defined JAVA_HOME call :check "%JAVA_HOME%\bin\java.exe"
if not defined WORK_JAVA for /f "delims=" %%J in ('where.exe java.exe 2^>nul') do call :check "%%J"
if not defined WORK_JAVA for /d %%J in ("%USERPROFILE%\.jdks\*21*" "%ProgramFiles%\Java\*21*" "%ProgramFiles%\Eclipse Adoptium\*21*") do call :check "%%~fJ\bin\java.exe"
if not defined WORK_JAVA (
  echo 请安装 Java 21 或更高版本，并将 JAVA_HOME 指向安装目录。
  goto failed
)
if not exist "%~dp0standalone\app\taskpilot.jar" (
  echo 未找到工作台。请完整解压项目，或运行 python build.py --test 重新生成。
  goto failed
)
echo 请在浏览器中打开下方本机地址。按 Ctrl+C 停止工作台。
"%WORK_JAVA%" -XX:+UseSerialGC -Xms16m -Xmx256m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar "%~dp0standalone\app\taskpilot.jar" %*
if errorlevel 1 goto failed
exit /b 0

:check
if defined WORK_JAVA exit /b 0
if not exist "%~1" exit /b 0
"%~1" -XX:+UseSerialGC -Xmx96m -XshowSettings:properties -version 2>&1 | findstr /R /C:"java.specification.version = 2[1-9]$" /C:"java.specification.version = [3-9][0-9]$" >nul
if not errorlevel 1 set "WORK_JAVA=%~1"
exit /b 0

:failed
echo 启动失败。请确认 Java 版本、应用依赖及端口是否可用。
pause
exit /b 1
