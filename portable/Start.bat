@echo off
chcp 65001 >nul 2>&1
setlocal EnableExtensions DisableDelayedExpansion
title GGGateway 2333  -  请勿关闭此窗口
pushd "%~dp0" || exit /b 1

set "PORT=2333"
set "URL=http://127.0.0.1:%PORT%/"
set "openBrowser=--open-browser"
if /i "%~1"=="--no-browser" set "openBrowser="
set "launchLink="
set "updated=no"

if not exist ".\runtime\bin\java.exe" goto notExtracted

netstat -ano | findstr /R /C:":%PORT% .*LISTENING" >nul 2>&1
if not errorlevel 1 goto alreadyRunning

cls
echo.
echo   ================================================================
echo      GGGateway 2333  正在启动
echo   ================================================================
echo.
echo      管理页地址   %URL%
echo.
echo      这个黑窗口就是服务本体，请保持它开着。
echo.
echo      不小心关了网页也没关系 ——
echo      把上面的地址复制到浏览器地址栏，随时能重新打开。
echo.
echo      要停止服务：直接关掉这个窗口，或按 Ctrl+C。
echo.
echo   ================================================================
echo.

call :checkJava >nul 2>&1
if not errorlevel 1 goto serve
set "linkRoot=%TEMP%"
call :tryLink
if defined launchLink goto serve
set "linkRoot=%SystemRoot%\Temp"
call :tryLink
if defined launchLink goto serve
call :checkJava
set "result=1"
echo.
echo  ［错误］无法从这个目录启动 Java。
echo          请把压缩包解压到路径较短、不含特殊符号的文件夹
echo          （例如 D:\GGGateway），再双击 Start.bat。
echo.
goto finish

:serve
if not exist ".\bin\waa-signer.exe" call :warnNoSigner
".\runtime\bin\java.exe" "-Dgggateway.home=." "-Dgggateway.portable=1" "-Dgggateway.updated=%updated%" -cp ".\lib\*" com.gggateway.windows.CandidateMainKt --serve %openBrowser%
set "result=%errorlevel%"
if "%result%"=="73" goto installUpdate
if "%updated%"=="yes" if exist ".\.gggateway-update\pending\switched" goto rollbackUpdate
goto finish

:installUpdate
echo 正在更新程序，数据目录保持不变，请勿关闭窗口。
set "openBrowser="
".\.gggateway-update\pending\runner\runtime\bin\java.exe" -cp ".\.gggateway-update\pending\runner\lib\*" com.gggateway.windows.runtime.WindowsPortableInstallerKt install
if errorlevel 2 goto updateError
if errorlevel 1 goto resumeOld
set "updated=yes"
goto serve

:rollbackUpdate
echo 新版未能启动，正在恢复。
".\.gggateway-update\pending\runner\runtime\bin\java.exe" -cp ".\.gggateway-update\pending\runner\lib\*" com.gggateway.windows.runtime.WindowsPortableInstallerKt restore
if errorlevel 1 goto updateError
:resumeOld
echo 保留原版本，正在重新启动。
set "updated=rollback"
goto serve

:updateError
echo 更新未能完成。请保留 .gggateway-update 中的备份和 data 文件夹，按使用说明恢复。
set "result=2"

:finish
if defined launchLink (
    popd
    rmdir "%launchLink%"
)
popd
if "%result%"=="0" exit /b 0
if /i "%~1"=="--no-browser" exit /b %result%
echo.
echo   GGGateway 已停止。上面是它最后的输出。
pause
exit /b %result%

:alreadyRunning
echo.
echo   GGGateway 似乎已经在运行了。
echo.
echo   正在为你打开管理页。
echo   地址   %URL%
echo.
echo   如果页面打不开，请回到原来的窗口查看状态。
start "" "%URL%"
timeout /t 3 >nul 2>&1
popd
exit /b 0

:notExtracted
echo.
echo   ［错误］没有找到 runtime\bin\java.exe。
echo          请先把这个 ZIP 完整解压，再在解压出来的文件夹里
echo          双击 Start.bat。（在压缩包预览里直接双击是打不开的）
echo.
pause
exit /b 1

:warnNoSigner
echo.
echo   ［提示］没有找到 bin\waa-signer.exe。
echo          本次只能查看和回放已有记录，无法发起新的 Gemini 生成。
echo.
exit /b 0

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
