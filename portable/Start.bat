@echo off
setlocal EnableExtensions DisableDelayedExpansion
title GGGateway 2333
pushd "%~dp0" || exit /b 1

set "openBrowser=--open-browser"
if /i "%~1"=="--no-browser" set "openBrowser="
if exist ".\runtime\bin\java.exe" goto serve
echo Please extract the entire ZIP, then run Start.bat in the extracted folder.
set "result=1"
goto finish

:serve
echo Press Ctrl+C in this window to stop GGGateway.
".\runtime\bin\java.exe" "-Dgggateway.home=." -cp ".\lib\*" com.gggateway.windows.CandidateMainKt --serve %openBrowser%
set "result=%errorlevel%"

:finish
popd
if "%result%"=="0" exit /b 0
if /i "%~1"=="--no-browser" exit /b %result%
echo GGGateway stopped. See the message above.
pause
exit /b %result%
