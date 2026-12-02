$ErrorActionPreference = 'Stop'
$path = Join-Path $PSScriptRoot 'app\src\main\AndroidManifest.xml'
$doc = New-Object System.Xml.XmlDocument
$doc.PreserveWhitespace = $true
$doc.Load($path)
$android = 'http://schemas.android.com/apk/res/android'
$ns = New-Object System.Xml.XmlNamespaceManager($doc.NameTable)
$ns.AddNamespace('android', $android)
$app = $doc.SelectSingleNode('/manifest/application')
if ($null -eq $app) { throw 'Application element missing from AndroidManifest.xml' }
$launcher = "*[self::activity or self::activity-alias][intent-filter/category[@android:name='android.intent.category.LAUNCHER']]"
$entries = @($app) + @($app.SelectNodes($launcher, $ns))
foreach ($entry in $entries) {
    $entry.SetAttribute('icon', $android, '@mipmap/rust_music_launcher') | Out-Null
    $entry.SetAttribute('roundIcon', $android, '@mipmap/rust_music_launcher') | Out-Null
}
$doc.Save($path)
Write-Host 'Vox launcher icon applied to the application and launcher entries.'
