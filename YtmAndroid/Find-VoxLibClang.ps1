$ErrorActionPreference = 'Stop'

Add-Type @'
using System;
using System.Runtime.InteropServices;
public static class VoxNativeDll {
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    public static extern IntPtr LoadLibraryEx(string name, IntPtr reserved, uint flags);

    [DllImport("kernel32.dll", ExactSpelling = true, CharSet = CharSet.Ansi)]
    public static extern IntPtr GetProcAddress(IntPtr module, string name);

    [DllImport("kernel32.dll", ExactSpelling = true)]
    public static extern bool FreeLibrary(IntPtr module);
}
'@

$locations = @(
    $env:LIBCLANG_PATH
    (Join-Path $env:ProgramFiles 'LLVM\bin')
    (Join-Path $env:LOCALAPPDATA 'Programs\LLVM\bin')
)
if ($env:VCINSTALLDIR) {
    $locations += (Join-Path $env:VCINSTALLDIR 'Tools\Llvm\x64\bin')
    $locations += (Join-Path $env:VCINSTALLDIR 'Tools\Llvm\bin')
}
$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
if (Test-Path -LiteralPath $vswhere -PathType Leaf) {
    foreach ($install in (& $vswhere -products '*' -property installationPath)) {
        $locations += (Join-Path $install 'VC\Tools\Llvm\x64\bin')
        $locations += (Join-Path $install 'VC\Tools\Llvm\bin')
    }
}
if ($env:LLVM_CONFIG_PATH) {
    $locations += (Split-Path -Parent $env:LLVM_CONFIG_PATH)
}
$locations += $env:Path -split ';'

$checked = @{}
foreach ($location in $locations) {
    if (-not $location) { continue }
    $location = [Environment]::ExpandEnvironmentVariables($location.Trim().Trim('"'))
    if (-not $location -or $location -match '(?i)[\\/]ndk[\\/]') { continue }
    $item = Get-Item -LiteralPath $location -ErrorAction SilentlyContinue
    if ($null -eq $item) { continue }
    $paths = if ($item.PSIsContainer) {
        @((Join-Path $item.FullName 'libclang.dll'), (Join-Path $item.FullName 'clang.dll'))
    } else {
        @($item.FullName)
    }
    foreach ($path in $paths) {
        if ($checked.ContainsKey($path) -or -not (Test-Path -LiteralPath $path -PathType Leaf)) {
            continue
        }
        $checked[$path] = $true
        # Search the DLL's own folder for its dependencies, as when added to PATH.
        $handle = [VoxNativeDll]::LoadLibraryEx($path, [IntPtr]::Zero, 8)
        if ($handle -eq [IntPtr]::Zero) { continue }
        try {
            if ([VoxNativeDll]::GetProcAddress($handle, 'clang_getClangVersion') -ne [IntPtr]::Zero) {
                Write-Output $path
                exit 0
            }
        } finally {
            [void][VoxNativeDll]::FreeLibrary($handle)
        }
    }
}
exit 1
