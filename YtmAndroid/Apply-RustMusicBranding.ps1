$ErrorActionPreference = 'Stop'

$manifestPath = Join-Path $PSScriptRoot 'app\src\main\AndroidManifest.xml'
if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) {
    throw "AndroidManifest.xml was not found at $manifestPath. Extract this ZIP into Documents first."
}

$manifest = New-Object System.Xml.XmlDocument
$manifest.PreserveWhitespace = $true
$manifest.Load($manifestPath)
$app = $manifest.SelectSingleNode('/manifest/application')
if ($null -eq $app) {
    throw "The manifest has no application element."
}

$android = 'http://schemas.android.com/apk/res/android'
$label = '@string/rust_music_app_name'
$icon = '@mipmap/rust_music_launcher'

$app.SetAttribute('label', $android, $label) | Out-Null
$app.SetAttribute('icon', $android, $icon) | Out-Null
$app.SetAttribute('roundIcon', $android, $icon) | Out-Null

$namespaces = New-Object System.Xml.XmlNamespaceManager($manifest.NameTable)
$namespaces.AddNamespace('android', $android)
foreach ($name in @('android.permission.RECORD_AUDIO', 'android.permission.INTERNET', 'android.permission.WAKE_LOCK', 'android.permission.POST_NOTIFICATIONS', 'android.permission.FOREGROUND_SERVICE', 'android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK')) {
    if (-not $manifest.SelectSingleNode("/manifest/uses-permission[@android:name='$name']", $namespaces)) {
        $permission = $manifest.CreateElement('uses-permission')
        $permission.SetAttribute('name', $android, $name) | Out-Null
        $manifest.DocumentElement.InsertBefore($permission, $app) | Out-Null
    }
}
$launcher = "intent-filter[category[@android:name='android.intent.category.LAUNCHER']]"
foreach ($entry in $app.SelectNodes("*[self::activity or self::activity-alias][$launcher]", $namespaces)) {
    $entry.SetAttribute('label', $android, $label) | Out-Null
    if ($entry.HasAttribute('icon', $android)) {
        $entry.SetAttribute('icon', $android, $icon) | Out-Null
    }
    if ($entry.HasAttribute('roundIcon', $android)) {
        $entry.SetAttribute('roundIcon', $android, $icon) | Out-Null
    }
}

$oauthActivityName = 'com.example.ytmandroid.VoxOAuthActivity'
if (-not $app.SelectSingleNode("activity[@android:name='$oauthActivityName']", $namespaces)) {
    $oauth = $manifest.CreateElement('activity')
    $oauth.SetAttribute('name', $android, $oauthActivityName) | Out-Null
    $oauth.SetAttribute('exported', $android, 'true') | Out-Null
    $oauth.SetAttribute('noHistory', $android, 'true') | Out-Null
    $oauth.SetAttribute('theme', $android, '@android:style/Theme.NoDisplay') | Out-Null
    $filter = $manifest.CreateElement('intent-filter')
    foreach ($entry in @(
        @{ tag = 'action'; name = 'android.intent.action.VIEW' },
        @{ tag = 'category'; name = 'android.intent.category.DEFAULT' },
        @{ tag = 'category'; name = 'android.intent.category.BROWSABLE' }
    )) {
        $node = $manifest.CreateElement($entry.tag)
        $node.SetAttribute('name', $android, $entry.name) | Out-Null
        $filter.AppendChild($node) | Out-Null
    }
    $data = $manifest.CreateElement('data')
    $data.SetAttribute('scheme', $android, 'com.example.ytmandroid') | Out-Null
    $data.SetAttribute('host', $android, 'vox-auth') | Out-Null
    $data.SetAttribute('path', $android, '/google') | Out-Null
    $filter.AppendChild($data) | Out-Null
    $oauth.AppendChild($filter) | Out-Null
    $app.AppendChild($oauth) | Out-Null
}

$nativeActivity = $app.SelectSingleNode("activity[contains(@android:name, 'YtmNativeActivity')]", $namespaces)
if ($null -ne $nativeActivity) {
    $nativeActivity.SetAttribute('theme', $android, '@style/VoxWindow') | Out-Null
}

if ($null -ne $nativeActivity -and -not $nativeActivity.SelectSingleNode("intent-filter[data[@android:mimeType='application/vnd.voxmusic.playlist+json']]", $namespaces)) {
    $filter = $manifest.CreateElement('intent-filter')
    foreach ($entry in @(
        @{ tag = 'action'; attribute = 'name'; value = 'android.intent.action.VIEW' },
        @{ tag = 'action'; attribute = 'name'; value = 'android.intent.action.SEND' },
        @{ tag = 'category'; attribute = 'name'; value = 'android.intent.category.DEFAULT' },
        @{ tag = 'data'; attribute = 'mimeType'; value = 'application/vnd.voxmusic.playlist+json' }
    )) {
        $node = $manifest.CreateElement($entry.tag)
        $node.SetAttribute($entry.attribute, $android, $entry.value) | Out-Null
        $filter.AppendChild($node) | Out-Null
    }
    $nativeActivity.AppendChild($filter) | Out-Null
}

$playlistAuthority = '${applicationId}.voxplaylists'
if (-not $app.SelectSingleNode("provider[@android:name='com.example.ytmandroid.VoxPlaylistFiles']", $namespaces)) {
    $provider = $manifest.CreateElement('provider')
    $provider.SetAttribute('name', $android, 'com.example.ytmandroid.VoxPlaylistFiles') | Out-Null
    $provider.SetAttribute('authorities', $android, $playlistAuthority) | Out-Null
    $provider.SetAttribute('exported', $android, 'false') | Out-Null
    $provider.SetAttribute('grantUriPermissions', $android, 'true') | Out-Null
    $app.AppendChild($provider) | Out-Null
}

$playbackService = 'com.example.ytmandroid.VoxPlaybackService' 
$service = $app.SelectSingleNode("service[@android:name='$playbackService']", $namespaces)
if ($null -eq $service) {
    $service = $manifest.CreateElement('service')
    $service.SetAttribute('name', $android, $playbackService) | Out-Null
    $app.AppendChild($service) | Out-Null
}
$service.SetAttribute('exported', $android, 'false') | Out-Null
$service.SetAttribute('foregroundServiceType', $android, 'mediaPlayback') | Out-Null
$service.SetAttribute('stopWithTask', $android, 'false') | Out-Null

$manifest.Save($manifestPath)
Write-Host 'Vox branding and app permissions applied.'
