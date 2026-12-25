@echo off
chcp 65001 >nul
set JAVA_HOME=C:\Android\jdk-17
set ANDROID_HOME=C:\Android\Sdk
set ANDROID_SDK_ROOT=C:\Android\Sdk
set GRADLE_USER_HOME=C:\Android\.gradle
set PATH=%JAVA_HOME%\bin;%ANDROID_HOME%\platform-tools;%PATH%

cd /d "%~dp0"
call "C:\Android\gradle-8.9\bin\gradle.bat" assembleDebug --no-daemon
if %ERRORLEVEL% NEQ 0 (
    echo.
    echo [编译失败] 请检查上方错误信息。
    pause
    exit /b %ERRORLEVEL%
)

set APP_VERSION=dev
for /f "tokens=1,2 delims==" %%A in (version.properties) do (
    if "%%A"=="VERSION_NAME" set APP_VERSION=%%B
)

copy /Y "C:\Android\builds\ASnapper\app\outputs\apk\debug\app-debug.apk" "ASnapper-v%APP_VERSION%-LSPosed-API102-debug.apk" >nul
echo.
echo [编译成功] 已生成安装包：ASnapper-v%APP_VERSION%-LSPosed-API102-debug.apk
pause
