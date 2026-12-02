@echo off
setlocal
rem Reuse native workspace code generation across release updates.
if not defined CARGO_PROFILE_RELEASE_LTO set "CARGO_PROFILE_RELEASE_LTO=off"
if not defined CARGO_PROFILE_RELEASE_CODEGEN_UNITS set "CARGO_PROFILE_RELEASE_CODEGEN_UNITS=4"
if not defined CARGO_PROFILE_RELEASE_INCREMENTAL set "CARGO_PROFILE_RELEASE_INCREMENTAL=true"
cd /d "%~dp0YtmAndroid" || exit /b 1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\Apply-RustMusicBranding.ps1
if errorlevel 1 exit /b %errorlevel%
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\Enable-VoxBackgroundBuild.ps1
if errorlevel 1 exit /b %errorlevel%
cd /d "%~dp0ytm-rs" || exit /b 1

rem Cargo NDK needs Android ARM64 libraries from the existing vcpkg setup.
set "VOX_ANDROID_OPENSSL=%USERPROFILE%\Documents\vcpkg\installed\arm64-android"
if not defined AARCH64_LINUX_ANDROID_OPENSSL_DIR if not defined AARCH64_LINUX_ANDROID_OPENSSL_LIB_DIR if not defined AARCH64_LINUX_ANDROID_OPENSSL_INCLUDE_DIR if not defined OPENSSL_DIR if not defined OPENSSL_LIB_DIR if not defined OPENSSL_INCLUDE_DIR (
    if exist "%VOX_ANDROID_OPENSSL%\include\openssl\ssl.h" if exist "%VOX_ANDROID_OPENSSL%\lib\libssl.a" if exist "%VOX_ANDROID_OPENSSL%\lib\libcrypto.a" (
        set "AARCH64_LINUX_ANDROID_OPENSSL_DIR=%VOX_ANDROID_OPENSSL%"
        if not defined AARCH64_LINUX_ANDROID_OPENSSL_STATIC if not defined OPENSSL_STATIC set "AARCH64_LINUX_ANDROID_OPENSSL_STATIC=1"
    )
)
if defined AARCH64_LINUX_ANDROID_OPENSSL_DIR echo Android OpenSSL: "%AARCH64_LINUX_ANDROID_OPENSSL_DIR%"
rem CPAL links libaaudio, which is available from Android API 26.
rem Use the same API level for cargo-ndk and bindgen.
if not defined CARGO_NDK_PLATFORM set "CARGO_NDK_PLATFORM=26"

rem Use the NDK's bundled C headers for Android bindgen.
if not defined ANDROID_NDK_HOME if exist "%LOCALAPPDATA%\Android\Sdk\ndk\30.0.16248370\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe" set "ANDROID_NDK_HOME=%LOCALAPPDATA%\Android\Sdk\ndk\30.0.16248370"
if defined ANDROID_NDK_HOME call :configure_bindgen

rem Bindgen runs on Windows. Find a loadable host DLL independently of NDK clang.
set "VOX_HOST_LIBCLANG="
for /f "usebackq delims=" %%L in (`powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0YtmAndroid\Find-VoxLibClang.ps1"`) do set "VOX_HOST_LIBCLANG=%%L"
if not defined VOX_HOST_LIBCLANG (
    echo Could not load Windows x64 libclang. Install LLVM with: winget install --id LLVM.LLVM -e
    echo If it is already installed, set LIBCLANG_PATH to its bin folder and rerun this script.
    exit /b 1
)
set "LIBCLANG_PATH=%VOX_HOST_LIBCLANG%"
for %%L in ("%VOX_HOST_LIBCLANG%") do (
    set "PATH=%%~dpL;%PATH%"
    if exist "%%~dpLclang.exe" set "CLANG_PATH=%%~dpLclang.exe"
)
echo Bindgen clang: "%CLANG_PATH%"
echo Bindgen Windows DLL: "%LIBCLANG_PATH%"
echo Bindgen Android target: aarch64-linux-android%CARGO_NDK_PLATFORM%

cargo ndk -t arm64-v8a --platform %CARGO_NDK_PLATFORM% -o ../YtmAndroid/app/src/main/jniLibs build --release --lib --features "eframe/android-native-activity,rquickjs/bindgen"
exit /b %errorlevel%

:configure_bindgen
set "VOX_NDK_LLVM=%ANDROID_NDK_HOME%\toolchains\llvm\prebuilt\windows-x86_64"
if not exist "%VOX_NDK_LLVM%\bin\clang.exe" exit /b 0
set "VOX_CLANG_RESOURCE="
for /d %%D in ("%VOX_NDK_LLVM%\lib\clang\*") do if exist "%%~fD\include\stdbool.h" set "VOX_CLANG_RESOURCE=%%~fD"
set "CLANG_PATH=%VOX_NDK_LLVM%\bin\clang.exe"
if not defined VOX_CLANG_RESOURCE exit /b 0
set "VOX_NDK_SYSROOT=%VOX_NDK_LLVM:\=/%/sysroot"
set "VOX_CLANG_RESOURCE=%VOX_CLANG_RESOURCE:\=/%"
set "BINDGEN_EXTRA_CLANG_ARGS_aarch64-linux-android=--target=aarch64-linux-android%CARGO_NDK_PLATFORM% --sysroot="%VOX_NDK_SYSROOT%" -resource-dir="%VOX_CLANG_RESOURCE%""
echo Bindgen headers: "%VOX_CLANG_RESOURCE%/include"
exit /b 0
