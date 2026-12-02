@echo off
setlocal DisableDelayedExpansion
set "VOX_ROOT=%~dp0"
set "VOX_DESKTOP="
for /f "usebackq delims=" %%D in (`powershell.exe -NoProfile -Command "[Environment]::GetFolderPath('DesktopDirectory')"`) do set "VOX_DESKTOP=%%D"
if not defined VOX_DESKTOP (
    echo Could not locate the Windows Desktop folder.
    exit /b 1
)
if not exist "%VOX_DESKTOP%\" (
    echo Windows Desktop folder was not found: "%VOX_DESKTOP%"
    exit /b 1
)
set "VOX_APK=%VOX_DESKTOP%\Vox.apk"
set "VOX_AUTO="
if /i "%~1"=="--auto-sign" set "VOX_AUTO=1"
set "VOX_KEY=%~1"
if not defined VOX_KEY set "VOX_KEY=%VOX_ROOT%vox-release.jks"
if not defined VOX_AUTO if not exist "%VOX_KEY%" (
    echo Release keystore was not found: "%VOX_KEY%"
    echo Pass the full path to your existing release keystore as the first argument.
    exit /b 1
)
if not defined JAVA_HOME if exist "C:\Program Files\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
set "VOX_SDK=%ANDROID_HOME%"
if not defined VOX_SDK set "VOX_SDK=%ANDROID_SDK_ROOT%"
if not defined VOX_SDK set "VOX_SDK=%LOCALAPPDATA%\Android\Sdk"
set "VOX_TOOLS="
for /f "delims=" %%D in ('dir /b /ad /o-n "%VOX_SDK%\build-tools" 2^>nul') do (
    if not defined VOX_TOOLS if exist "%VOX_SDK%\build-tools\%%D\apksigner.bat" if exist "%VOX_SDK%\build-tools\%%D\zipalign.exe" (
        set "VOX_TOOLS=%VOX_SDK%\build-tools\%%D"
    )
)
if not defined VOX_TOOLS (
    echo Install Android SDK Build-Tools in Android Studio first.
    exit /b 1
)

call "%VOX_ROOT%Build-Vox-Account.cmd"
if errorlevel 1 exit /b 1
echo FINISHED - Vox native build
cd /d "%VOX_ROOT%YtmAndroid" || exit /b 1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%VOX_ROOT%Vox-BumpVersion.ps1"
if errorlevel 1 exit /b 1
call gradlew.bat :app:assembleRelease
if errorlevel 1 exit /b 1

set "VOX_OUTPUT=app\build\outputs\apk\release"
set "VOX_ALIGNED=%VOX_OUTPUT%\vox-aligned.apk"
"%VOX_TOOLS%\zipalign.exe" -f -P 16 4 "%VOX_OUTPUT%\app-release-unsigned.apk" "%VOX_ALIGNED%"
if errorlevel 1 exit /b 1

if defined VOX_AUTO (
    powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%VOX_ROOT%Vox-AutoSign.ps1" -Signer "%VOX_TOOLS%\apksigner.bat" -Aligned "%VOX_ALIGNED%" -Apk "%VOX_APK%"
) else if "%~2"=="" (
    call "%VOX_TOOLS%\apksigner.bat" sign --ks "%VOX_KEY%" --out "%VOX_APK%" "%VOX_ALIGNED%"
) else (
    call "%VOX_TOOLS%\apksigner.bat" sign --ks "%VOX_KEY%" --ks-key-alias "%~2" --out "%VOX_APK%" "%VOX_ALIGNED%"
)
if errorlevel 1 exit /b 1
call "%VOX_TOOLS%\apksigner.bat" verify "%VOX_APK%"
if errorlevel 1 exit /b 1
echo Signed release APK: "%VOX_APK%"

if "%VOX_SKIP_ADB%"=="1" exit /b 0
if not exist "%VOX_SDK%\platform-tools\adb.exe" exit /b 0
set "VOX_ADB=%VOX_SDK%\platform-tools\adb.exe"
"%VOX_ADB%" get-state >nul 2>&1
if errorlevel 1 (
    echo Connect one authorized phone through Wireless Debugging to install the saved APK.
    exit /b 0
)
"%VOX_ADB%" install -r "%VOX_APK%"
if errorlevel 1 exit /b 1
echo FINISHED - Vox release installed
exit /b 0
