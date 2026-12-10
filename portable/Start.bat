@echo off
setlocal EnableExtensions DisableDelayedExpansion
title GGGateway 2333
pushd "%~dp0" || exit /b 1

set "openBrowser=--open-browser"
if /i "%~1"=="--no-browser" set "openBrowser="
set "launchLink="
if exist ".\runtime\bin\java.exe" goto checkPath
echo Please extract the entire ZIP, then run Start.bat in the extracted folder.
set "result=1"
goto finish

:checkPath
call :checkJava >nul 2>&1
if not errorlevel 1 goto serve
rem Java 21 can fail to load its DLLs or JARs through a path outside the system code page.
set "linkRoot=%TEMP%"
call :tryLink
if defined launchLink goto serve
set "linkRoot=%SystemRoot%\Temp"
call :tryLink
if defined launchLink goto serve
call :checkJava
set "result=1"
echo Could not start Java from this folder. Try extracting to a folder with a short ASCII name.
goto finish

:serve
if exist ".\bin\waa-signer.exe" goto run
echo.
echo  [Signing component missing]
echo  GGGateway is starting in record-replay mode only.
echo  To enable new Gemini generations, download waa-signer.exe and put it in:
echo      %CD%\bin\
echo  Source and checksum: see README.md -^> Signing component
echo.
:run
echo Press Ctrl+C in this window to stop GGGateway.
".\runtime\bin\java.exe" "-Dgggateway.home=." -cp ".\lib\*" com.gggateway.windows.CandidateMainKt --serve %openBrowser%
set "result=%errorlevel%"

:finish
if defined launchLink (
    popd
    rmdir "%launchLink%"
)
popd
if "%result%"=="0" exit /b 0
if /i "%~1"=="--no-browser" exit /b %result%
echo GGGateway stopped. See the message above.
pause
exit /b %result%

:checkJava
".\runtime\bin\java.exe" "-Dgggateway.home=." -cp ".\lib\*" com.gggateway.windows.CandidateMainKt --check
exit /b %errorlevel%

:tryLink
if not defined linkRoot exit /b 1
set "linkPath=%linkRoot%\GGGateway-%RANDOM%-%RANDOM%-%RANDOM%"
mklink /J "%linkPath%" "%CD%" >nul 2>&1 || exit /b 1
pushd "%linkPath%" || goto discardLink
call :checkJava >nul 2>&1
if errorlevel 1 (
    popd
    goto discardLink
)
set "launchLink=%linkPath%"
exit /b 0

:discardLink
rmdir "%linkPath%"
exit /b 1
