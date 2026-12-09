@echo off
setlocal
if exist "%~dp0.tools\jdk-21\bin\javac.exe" set "JAVA_HOME=%~dp0.tools\jdk-21"
set "MAVEN_USER_HOME=%~dp0.tools\maven"
pushd "%~dp0itpilot-backend" || exit /b 1
call mvnw.cmd "-Dmaven.repo.local=%MAVEN_USER_HOME%\repository" %*
set "result=%errorlevel%"
popd
exit /b %result%
