$ErrorActionPreference = 'Stop'
$manifest = Join-Path $PSScriptRoot '../ytm-rs/Cargo.toml'
$text = [IO.File]::ReadAllText($manifest)
$section = [regex]'(?ms)^([ \t]*\[target\.[^\r\n]*cfg\(target_os\s*=\s*"android"\)[^\r\n]*\.dependencies\][ \t]*)(\r?\n)(.*?)(?=^\[|\z)'
$match = $section.Match($text)
if (!$match.Success) {
    throw "Could not find the Android dependencies in $manifest."
}

if ($match.Groups[3].Value -notmatch '(?m)^\s*winit\s*=') {
    $position = $match.Groups[3].Index
    $dependency = 'winit = { path = "vendor/winit", default-features = false }'
    $text = $text.Insert($position, $dependency + $match.Groups[2].Value)
    [IO.File]::WriteAllText($manifest, $text, [Text.UTF8Encoding]::new($false))
}
