$ErrorActionPreference = 'Stop'

try {
    $appDirectory = Join-Path $PSScriptRoot 'YtmAndroid/app'
    $gradle = Join-Path $appDirectory 'build.gradle.kts'
    if (!(Test-Path -LiteralPath $gradle -PathType Leaf)) {
        $gradle = Join-Path $appDirectory 'build.gradle'
    }
    $source = [IO.File]::ReadAllText($gradle)
    $codePattern = [regex]'(?m)^([ \t]*versionCode[ \t]*(?:=[ \t]*)?)(\d+)(?=[ \t]*;?[ \t]*(?://[^\r\n]*)?\r?$)'
    $namePattern = [regex]'(?m)^([ \t]*versionName[ \t]*(?:=[ \t]*)?)(["''])(\d+(?:\.\d+)*)(\2)(?=[ \t]*;?[ \t]*(?://[^\r\n]*)?\r?$)'
    if ($codePattern.Matches($source).Count -ne 1 -or $namePattern.Matches($source).Count -ne 1) {
        throw 'Expected a single literal versionCode and a numeric versionName in the app Gradle file.'
    }

    $code = [long]$codePattern.Match($source).Groups[2].Value
    $name = $namePattern.Match($source).Groups[3].Value
    if ($code -lt 1 -or $code -ge 2100000000) {
        throw 'versionCode is outside the supported release range.'
    }
    $nextCode = $code + 1
    $parts = $name.Split('.')
    if ($parts.Count -eq 2) {
        # Legacy 1.22 represents 22 releases within major version 1.
        $major = [long]$parts[0]
        $revision = [long]$parts[1]
    } elseif ($parts.Count -eq 3 -and $name -match '^[0-9]\.[0-9]\.[0-9]$') {
        $major = [long]$parts[0]
        $revision = [long]$parts[1] + 10 * [long]$parts[2]
    } else {
        throw "Unsupported Vox versionName: $name"
    }
    if ($major -gt 9 -or $revision -gt 99 -or ($major -eq 9 -and $revision -eq 99)) {
        throw "Vox versionName is outside the three-digit release range: $name"
    }

    $revision++
    if ($revision -eq 100) {
        $major++
        $revision = 0
    }
    $ones = $revision % 10
    $tens = [math]::Floor($revision / 10)
    $nextName = "$major.$ones.$tens"

    $updated = $codePattern.Replace($source, { param($match) $match.Groups[1].Value + $nextCode })
    $updated = $namePattern.Replace($updated, {
        param($match)
        $match.Groups[1].Value + $match.Groups[2].Value + $nextName + $match.Groups[4].Value
    })

    $temp = Join-Path $appDirectory ('.vox-version-' + [guid]::NewGuid().ToString('N') + '.tmp')
    $backup = "$temp.bak"
    try {
        [IO.File]::WriteAllText($temp, $updated, [Text.UTF8Encoding]::new($false))
        [IO.File]::Replace($temp, $gradle, $backup)
    } finally {
        foreach ($path in @($temp, $backup)) {
            if (Test-Path -LiteralPath $path -PathType Leaf) {
                Remove-Item -LiteralPath $path -Force
            }
        }
    }

    Write-Host "Vox version: $name -> $nextName (versionCode $code -> $nextCode)"
} catch {
    Write-Error -ErrorAction Continue $_
    exit 1
}
