param()
$ErrorActionPreference = 'Stop'
$pilotProject = Split-Path -Parent $PSScriptRoot
$pilotRelease = Join-Path $pilotProject 'release\traffic-pilot-20261124-candidate'
$pilotPreview = Join-Path $pilotProject 'preview\traffic-pilot-1.4.5'
$pilotHost = Get-Content -LiteralPath (Join-Path $pilotPreview 'policy-vectors.json') -Raw | ConvertFrom-Json
$pilotBridge = Get-Content -LiteralPath (Join-Path $pilotProject 'traffic-pilot-bridge\resumed-build-report.json') -Raw | ConvertFrom-Json
$pilotFirmware = Get-Content -LiteralPath (Join-Path $pilotProject 'amapnavi185\build-pilot-candidate\validation.json') -Raw | ConvertFrom-Json
$pilotScheduler = Get-Content -LiteralPath (Join-Path $pilotProject 'traffic-pilot-bridge\host-test-report.json') -Raw | ConvertFrom-Json
if ($pilotHost.tests.failures -ne 0 -or !$pilotScheduler.passed -or
    $pilotFirmware.policy_tests.result -ne 'passed') { throw 'A required validation did not pass.' }
$pilotPolicyPath = Join-Path $pilotProject 'app\app\src\main\java\com\example\myapplication\TrafficPilotPolicy.kt'
if ((Get-FileHash -LiteralPath $pilotPolicyPath -Algorithm SHA256).Hash.ToLowerInvariant() -ne
    $pilotHost.production_policy_sha256) { throw 'Preview policy differs from the tested production policy.' }
New-Item -ItemType Directory -Path $pilotRelease -Force | Out-Null
$pilotInputs = @(
    @{Source='app\app\build\outputs\apk\debug\app-debug.apk'; Name='Navigation-1.1.0-TrafficPilot.apk'; Role='Navigation'; Package='com.example.myapplication'},
    @{Source='traffic-pilot-bridge\dist\RedGreenPilot-3.0.0-LocalBridge-v1-resumed.apk'; Name='RedGreenPilot-3.0.0-LocalBridge-v1.apk'; Role='红绿灯领航本地桥接版'; Package='com.mojoxing.light'},
    @{Source='amapnavi185\build-pilot-candidate\amapnavi185.ino.bin'; Name='NaviRelay-185-1.4.5-pilot.bin'; Role='1.85 接收端应用镜像'; Package=''}
)
$pilotArtifacts = @()
foreach ($pilotInput in $pilotInputs) {
    $pilotSource = Join-Path $pilotProject $pilotInput.Source
    $pilotHash = (Get-FileHash -LiteralPath $pilotSource -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($pilotInput.Role -eq '红绿灯领航本地桥接版' -and $pilotHash -ne $pilotBridge.candidate_sha256) {
        throw 'Bridge APK differs from its independent validation report.'
    }
    if ($pilotInput.Role -eq '1.85 接收端应用镜像' -and $pilotHash -ne $pilotFirmware.application.sha256) {
        throw 'Firmware differs from its independent validation report.'
    }
    $pilotTarget = Join-Path $pilotRelease $pilotInput.Name
    Copy-Item -LiteralPath $pilotSource -Destination $pilotTarget -Force
    if ((Get-FileHash -LiteralPath $pilotTarget -Algorithm SHA256).Hash.ToLowerInvariant() -ne $pilotHash) {
        throw 'Release artifact copy verification failed.'
    }
    $pilotArtifacts += [ordered]@{file=$pilotInput.Name;role=$pilotInput.Role;package=$pilotInput.Package;
        bytes=(Get-Item -LiteralPath $pilotTarget).Length;sha256=$pilotHash}
}
Copy-Item -LiteralPath (Join-Path $pilotProject 'traffic-pilot-bridge\resumed-build-report.json') -Destination (Join-Path $pilotRelease 'bridge-validation.json') -Force
Copy-Item -LiteralPath (Join-Path $pilotProject 'traffic-pilot-bridge\host-test-report.json') -Destination (Join-Path $pilotRelease 'bridge-host-tests.json') -Force
Copy-Item -LiteralPath (Join-Path $pilotProject 'amapnavi185\build-pilot-candidate\validation.json') -Destination (Join-Path $pilotRelease 'receiver-validation.json') -Force
Copy-Item -LiteralPath (Join-Path $pilotPreview 'policy-vectors.json') -Destination (Join-Path $pilotRelease 'policy-tests-and-vectors.json') -Force
$pilotSourceFiles = @(
    'app\app\src\main\AndroidManifest.xml', 'app\app\build.gradle.kts', 'app\settings.gradle.kts',
    'app\app\src\main\java\com\example\myapplication\MainActivity.kt',
    'app\app\src\main\java\com\example\myapplication\NaviRelayService.kt',
    'app\app\src\main\java\com\example\myapplication\NaviState.kt',
    'app\app\src\main\java\com\example\myapplication\BleNaviClient.kt',
    'app\app\src\main\java\com\example\myapplication\BleNaviServer.kt',
    'app\app\src\main\java\com\example\myapplication\TrafficPilotPolicy.kt',
    'app\app\src\main\java\com\example\myapplication\TrafficPilotDecoder.kt',
    'app\app\src\main\java\com\example\myapplication\TrafficPilotWireBudget.kt',
    'amapnavi185\amapnavi185.ino', 'amapnavi185\traffic_light_policy.h',
    'amapnavi185\navi_data.h', 'amapnavi185\ui_round.h', 'amapnavi185\ui_round.cpp',
    'traffic-pilot-bridge\src\com\navhud\trafficpilot\LocalBridge.java',
    'traffic-pilot-bridge\src\com\navhud\trafficpilot\BridgePayload.java'
)
$pilotSourceHashes = foreach ($pilotSourceFile in $pilotSourceFiles) {
    [ordered]@{file=$pilotSourceFile;sha256=(Get-FileHash -LiteralPath (Join-Path $pilotProject $pilotSourceFile) -Algorithm SHA256).Hash.ToLowerInvariant()}
}
$pilotManifest = [ordered]@{
    date='2026-11-24'; stage='candidate-awaiting-user-preview-confirmation'; deployment_performed=$false;
    project=$pilotProject; artifacts=$pilotArtifacts;
    shared_apk_certificate_sha256=$pilotBridge.signer_certificate_sha256;
    installed_amap_base_sha256='2a33a449c2e6313577df61d4402b62fbe5892999638fb0357a9e6062b79e51ad';
    validation=[ordered]@{amap_gradle_assemble_and_unit_tests='passed';host_junit_tests=$pilotHost.tests;
        bridge_host_assertions=$pilotScheduler.assertions;receiver_static_asserts=23;
        bridge_original_payload_entries_unchanged=$pilotBridge.unchanged_entry_count;
        browser_checks=@('explicit red-to-green','stale source hidden','missing direction hidden','left mapping','disable clears','390px no horizontal overflow','no console errors')};
    preview=[ordered]@{url='http://127.0.0.1:18765';file='preview\traffic-pilot-1.4.5\index.html';
        evidence='Actual production policy host execution with synthetic inputs; layout is illustrative, not a physical LCD capture.'};
    source_hashes=$pilotSourceHashes;
    installation_order=@('Navigation update, same certificate as installed app',
        'Replace original 红绿灯领航 only after confirmation; signature change requires uninstall and clears its app data',
        'User completes login/location/background settings; verify real SDK data before receiver deployment');
    unverified=@('Vendor SDK authorization after APK resigning','Real intersection data and source refresh cadence',
        'Phone screen-off/Doze behavior','Physical BLE and LCD','Actual receiver identity and flash layout before any write')
}
$pilotUtf8 = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText((Join-Path $pilotRelease 'manifest.json'), ($pilotManifest | ConvertTo-Json -Depth 12), $pilotUtf8)
$pilotBuildStatus = [ordered]@{summary="两个 APK 与 1.85 接收端固件已生成；$($pilotHost.tests.run) 项真实 JSON/策略主机测试、44 项桥接断言、23 项接收端断言通过。预览通过换灯、过期清除、方向选择与开关检查。尚未部署，真实路口与 SDK 授权待实测。";stage='candidate';deployment_performed=$false}
[System.IO.File]::WriteAllText((Join-Path $pilotPreview 'build-status.json'), ($pilotBuildStatus | ConvertTo-Json), $pilotUtf8)
# Produce a self-contained file: file:// previews must not depend on fetch/CORS
# or on the local HTTP helper remaining alive after this chat.
$pilotHtml = Get-Content -LiteralPath (Join-Path $pilotPreview 'index.html') -Raw
$pilotEmbeddedVectors = ($pilotHost | ConvertTo-Json -Depth 20 -Compress).Replace('</', '<\/')
$pilotEmbeddedBuild = ($pilotBuildStatus | ConvertTo-Json -Compress).Replace('</', '<\/')
$pilotEmbedded = '<script>window.TRAFFIC_PILOT_VECTORS=' + $pilotEmbeddedVectors + ';window.TRAFFIC_PILOT_BUILD=' + $pilotEmbeddedBuild + ';</script>'
$pilotStandalone = $pilotHtml.Replace('</head>', $pilotEmbedded + '</head>')
[System.IO.File]::WriteAllText((Join-Path $pilotRelease 'preview.html'), $pilotStandalone, $pilotUtf8)
[System.IO.File]::WriteAllText((Join-Path $pilotPreview 'standalone.html'), $pilotStandalone, $pilotUtf8)
Write-Output ('Release: ' + $pilotRelease)
$pilotArtifacts | ConvertTo-Json -Depth 4
