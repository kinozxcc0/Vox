[CmdletBinding(DefaultParameterSetName = 'Sign')]
param(
    [Parameter(Mandatory, ParameterSetName = 'Sign')][string]$Signer,
    [Parameter(Mandatory, ParameterSetName = 'Sign')][string]$Aligned,
    [Parameter(Mandatory, ParameterSetName = 'Sign')][string]$Apk,
    [Parameter(Mandatory, ParameterSetName = 'Recovery')][switch]$ShowRecoveryPassword
)

$ErrorActionPreference = 'Stop'
$identity = Join-Path $PSScriptRoot 'VoxReleaseSigning'
$key = Join-Path $identity 'vox-release.jks'
$secret = Join-Path $identity 'signing-password.dpapi'
$pending = "$identity.pending"

try {
    if (!(Test-Path -LiteralPath $identity)) {
        if ($ShowRecoveryPassword) { throw "Release signing has not been configured." }
        if (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'vox-release.jks')) {
            throw "An existing vox-release.jks was found. Use it to keep the same signing identity: Release-Vox.cmd your-release.jks vox"
        }
        if (Test-Path -LiteralPath $pending) {
            throw "Signing setup was interrupted. Check the VoxReleaseSigning.pending folder before generating a new key."
        }
        $keytool = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\keytool.exe' } else { 'keytool.exe' }
        Get-Command $keytool -ErrorAction Stop | Out-Null
        New-Item -ItemType Directory -Path $pending | Out-Null
        $random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
        $bytes = New-Object 'byte[]' 32
        try {
            $random.GetBytes($bytes)
            $env:VOX_SIGNING_SECRET = [Convert]::ToBase64String($bytes)
        } finally {
            $random.Dispose()
            [Array]::Clear($bytes, 0, $bytes.Length)
        }
        try {
            $secure = ConvertTo-SecureString $env:VOX_SIGNING_SECRET -AsPlainText -Force
            $secure | ConvertFrom-SecureString | Set-Content -LiteralPath (Join-Path $pending 'signing-password.dpapi') -Encoding ASCII
            & $keytool -genkeypair -keystore (Join-Path $pending 'vox-release.jks') -storetype PKCS12 -alias vox -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=Vox Music' -storepass:env VOX_SIGNING_SECRET
            if ($LASTEXITCODE -ne 0) { throw "Creating the Vox release key failed." }
            Rename-Item -LiteralPath $pending -NewName 'VoxReleaseSigning'
            Write-Host "Created Vox production signing key at $key"
        } catch {
            # This staging directory is owned by this run and has never signed an APK.
            if (Test-Path -LiteralPath $pending) { Remove-Item -LiteralPath $pending -Recurse -Force }
            throw
        }
    }
    if (!(Test-Path -LiteralPath $key -PathType Leaf) -or !(Test-Path -LiteralPath $secret -PathType Leaf)) {
        throw "The release key or encrypted password is missing. Restore VoxReleaseSigning from your backup."
    }
    $secure = Get-Content -LiteralPath $secret -Raw | ForEach-Object { ConvertTo-SecureString $_.Trim() }
    $credential = [System.Management.Automation.PSCredential]::new('vox', $secure)
    if ($ShowRecoveryPassword) {
        $credential.GetNetworkCredential().Password
        exit 0
    }
    $env:VOX_SIGNING_SECRET = $credential.GetNetworkCredential().Password
    & $Signer sign --ks $key --ks-key-alias vox --ks-pass env:VOX_SIGNING_SECRET --key-pass env:VOX_SIGNING_SECRET --out $Apk $Aligned
    if ($LASTEXITCODE -ne 0) { throw 'Signing the release APK failed.' }
    exit 0
} catch {
    Write-Error -ErrorAction Continue $_
    exit 1
} finally {
    Remove-Item Env:VOX_SIGNING_SECRET -ErrorAction SilentlyContinue
}
