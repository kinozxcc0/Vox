param([string]$WebClientId)
$ErrorActionPreference = 'Stop'
$kotlinBuild = Join-Path $PSScriptRoot 'app\build.gradle.kts'
$groovyBuild = Join-Path $PSScriptRoot 'app\build.gradle'
$gradle = if (Test-Path -LiteralPath $kotlinBuild) { $kotlinBuild } elseif (Test-Path -LiteralPath $groovyBuild) { $groovyBuild } else { throw 'Android app Gradle file not found.' }
$content = [IO.File]::ReadAllText($gradle)
$lines = @()
$dependencies = [ordered]@{
    'androidx.credentials:credentials:' = '1.5.0'
    'androidx.credentials:credentials-play-services-auth:' = '1.5.0'
    'com.google.android.libraries.identity.googleid:googleid:' = '1.1.1'
}
foreach ($dependency in $dependencies.Keys) {
    if (!$content.Contains($dependency)) {
        $lines += '    implementation("' + $dependency + $dependencies[$dependency] + '")'
    }
}
if ($lines.Count -gt 0) {
    $block = [regex]::Match($content, '(?m)^dependencies\s*\{')
    if (!$block.Success) { throw 'Could not find the app dependencies block.' }
    $content = $content.Insert($block.Index + $block.Length, "`r`n" + ($lines -join "`r`n"))
    [IO.File]::WriteAllText($gradle, $content, [Text.UTF8Encoding]::new($false))
}
if ($WebClientId) {
    if ($WebClientId -notmatch '^[0-9]+-[a-zA-Z0-9_-]+\.apps\.googleusercontent\.com$') {
        throw 'Use the Google OAuth Web client ID, ending in .apps.googleusercontent.com.'
    }
    $values = Join-Path $PSScriptRoot 'app\src\main\res\values'
    [IO.Directory]::CreateDirectory($values) | Out-Null
    $xml = '<resources><string name="vox_google_web_client_id" translatable="false">' + $WebClientId + '</string></resources>'
    [IO.File]::WriteAllText((Join-Path $values 'vox_google_client.xml'), $xml, [Text.UTF8Encoding]::new($false))
} elseif (!(Test-Path -LiteralPath (Join-Path $PSScriptRoot 'app\src\main\res\values\vox_google_client.xml'))) {
    $values = Join-Path $PSScriptRoot 'app\src\main\res\values'
    [IO.Directory]::CreateDirectory($values) | Out-Null
    $xml = '<resources><string name="vox_google_web_client_id" translatable="false"></string></resources>'
    [IO.File]::WriteAllText((Join-Path $values 'vox_google_client.xml'), $xml, [Text.UTF8Encoding]::new($false))
    Write-Warning 'Dependencies installed. Run setup with -WebClientId to enable Google sign-in.' 
}
