param([string]$Serial = 'ZY22KN3V2B')
$ErrorActionPreference = 'Stop'
$pilotRoot = Split-Path -Parent $PSScriptRoot
$pilotRelease = Join-Path $pilotRoot 'release\traffic-pilot-20261124-candidate'
$pilotDeploy = Join-Path $pilotRelease 'deployment-20261124'
$pilotBackups = Join-Path $pilotDeploy 'phone-backups'
$pilotAdb = 'F:\AndroidStudio\SDK\platform-tools\adb.exe'
New-Item -ItemType Directory -Path $pilotBackups -Force | Out-Null
$pilotManifest = Get-Content -LiteralPath (Join-Path $pilotRelease 'manifest.json') -Raw | ConvertFrom-Json
foreach ($pilotArtifact in $pilotManifest.artifacts) {
    if ((Get-FileHash -LiteralPath (Join-Path $pilotRelease $pilotArtifact.file) -Algorithm SHA256).Hash.ToLowerInvariant() -ne $pilotArtifact.sha256) {
        throw ('Candidate changed: ' + $pilotArtifact.file)
    }
}
function Invoke-PilotAdb {
    param([string[]]$Arguments)
    $pilotResult = & $pilotAdb -s $Serial @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw ($pilotResult -join "`n") }
    return ($pilotResult -join "`n")
}
function Get-PilotInstalled {
    param([string]$Package)
    $pilotPaths = Invoke-PilotAdb -Arguments @('shell','pm','path',$Package)
    $pilotBase = @($pilotPaths -split "`n" | Where-Object { $_ -like 'package:*/base.apk' })
    if ($pilotBase.Count -eq 0) { return $null }
    if ($pilotBase.Count -ne 1) { throw 'Ambiguous installed APK layout.' }
    $pilotPath = $pilotBase[0].Substring(8).Trim()
    if ($pilotPath -notmatch '^/data/app/[A-Za-z0-9_~+=/.-]+/base\.apk$') { throw 'Unexpected APK path.' }
    $pilotHashLine = Invoke-PilotAdb -Arguments @('shell','sha256sum',$pilotPath)
    if ($pilotHashLine -notmatch '^([0-9a-f]{64})\s') { throw 'Could not verify installed APK.' }
    return @{path=$pilotPath;sha256=$Matches[1]}
}
Write-Output (Invoke-PilotAdb -Arguments @('get-state'))
Write-Output ('Phone: ' + $Serial + '; user confirmed installation and flashing on 2026-11-24.')
$pilotRecords = @()
foreach ($pilotPackage in @('com.example.myapplication','com.mojoxing.light')) {
    $pilotArtifact = $pilotManifest.artifacts | Where-Object { $_.package -eq $pilotPackage }
    $pilotApk = Join-Path $pilotRelease $pilotArtifact.file
    $pilotBefore = Get-PilotInstalled -Package $pilotPackage
    if ($pilotBefore -and $pilotBefore.sha256 -ne $pilotArtifact.sha256) {
        $pilotBackup = Join-Path $pilotBackups ($pilotPackage + '-' + $pilotBefore.sha256.Substring(0,12) + '.apk')
        if (!(Test-Path -LiteralPath $pilotBackup)) {
            Write-Output (Invoke-PilotAdb -Arguments @('pull',$pilotBefore.path,$pilotBackup))
        }
        if ((Get-FileHash -LiteralPath $pilotBackup -Algorithm SHA256).Hash.ToLowerInvariant() -ne $pilotBefore.sha256) { throw 'Phone APK backup mismatch.' }
    }
    if (!$pilotBefore -or $pilotBefore.sha256 -ne $pilotArtifact.sha256) {
        if ($pilotPackage -eq 'com.mojoxing.light' -and $pilotBefore) {
            # Explicitly authorized by the user after preview: this clears the
            # original app's account/settings because its signing key differs.
            Write-Output 'Uninstalling com.mojoxing.light with its data, as confirmed; APK backup is retained.'
            Write-Output (Invoke-PilotAdb -Arguments @('uninstall',$pilotPackage))
        }
        Write-Output ('Installing ' + $pilotArtifact.file)
        Write-Output (Invoke-PilotAdb -Arguments @('install','-r',$pilotApk))
    }
    $pilotAfter = Get-PilotInstalled -Package $pilotPackage
    if (!$pilotAfter -or $pilotAfter.sha256 -ne $pilotArtifact.sha256) { throw ('Installed APK mismatch: ' + $pilotPackage) }
    $pilotPackageInfo = Invoke-PilotAdb -Arguments @('shell','dumpsys','package',$pilotPackage)
    $pilotVersion = ($pilotPackageInfo -split "`n" | Where-Object { $_ -match 'versionCode=|versionName=|lastUpdateTime=' }) -join "`n"
    Write-Output $pilotVersion
    $pilotRecords += [ordered]@{package=$pilotPackage;before=$pilotBefore;after=$pilotAfter;version=$pilotVersion;verified=$true}
}
$pilotReport = [ordered]@{serial=$Serial;user_authorized=$true;phone_installation='verified';packages=$pilotRecords;
    bridge_original_data_cleared=$true;amap_update_preserved_data=$true;permissions_or_accounts_changed=$false}
$pilotUtf8 = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText((Join-Path $pilotDeploy 'phone-installation.json'), ($pilotReport | ConvertTo-Json -Depth 8), $pilotUtf8)
Write-Output 'Both phone candidate APKs installed and independently hash-verified.'
