param(
    [string]$Apk = "$PSScriptRoot\..\app\build\outputs\apk\debug\app-debug.apk"
)
$ErrorActionPreference = 'Stop'
$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr' }
$tools = Join-Path $sdk 'build-tools\36.0.0'
$Apk = (Resolve-Path -LiteralPath $Apk).Path
& "$tools\apksigner.bat" verify --verbose $Apk
if ($LASTEXITCODE -ne 0) { throw 'APK signature check failed.' }
$manifest = (& "$tools\aapt.exe" dump xmltree $Apk AndroidManifest.xml) -join "`n"
if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect packaged manifest.' }
$activities = $manifest -split 'E: activity \(line='
$entries = @{
    'app.inkhome.MainActivity' = @('android.intent.action.MAIN','android.intent.category.LAUNCHER')
    'app.inkhome.HomeActivity' = @('android.intent.action.MAIN','android.intent.category.HOME','android.intent.category.DEFAULT')
}
foreach ($name in $entries.Keys) {
    $parts = @($activities | Where-Object { $_.Contains($name) })
    if ($parts.Count -ne 1) { throw "Expected one entry for $name" }
    foreach ($item in $entries[$name]) {
        if (-not $parts[0].Contains($item)) { throw "Missing $item in $name" }
    }
    Write-Output "Verified $name"
}
$permissions = @(& "$tools\aapt.exe" dump permissions $Apk | Where-Object { $_ -match '^uses-permission' } | ForEach-Object { $_.Trim() } | Sort-Object)
$expected = @(
    "uses-permission: name='android.permission.ACCESS_NETWORK_STATE'",
    "uses-permission: name='android.permission.ACCESS_WIFI_STATE'",
    "uses-permission: name='android.permission.CHANGE_WIFI_STATE'",
    "uses-permission: name='android.permission.INTERNET'",
    "uses-permission: name='android.permission.REQUEST_INSTALL_PACKAGES'",
    "uses-permission: name='android.permission.WRITE_SETTINGS'"
)
if ($LASTEXITCODE -ne 0 -or $permissions.Count -ne $expected.Count -or
    ($permissions -join ';') -ne ($expected -join ';')) {
    throw "Expected only ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE, CHANGE_WIFI_STATE, INTERNET, REQUEST_INSTALL_PACKAGES, and WRITE_SETTINGS, got: $($permissions -join ', ')"
}
Write-Output 'Verified ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE, CHANGE_WIFI_STATE, INTERNET, REQUEST_INSTALL_PACKAGES, and WRITE_SETTINGS only'
Get-FileHash -Algorithm SHA256 -LiteralPath $Apk | Format-List Hash,Path
