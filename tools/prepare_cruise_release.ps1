$ErrorActionPreference='Stop'
$cruiseRoot=Split-Path -Parent $PSScriptRoot
$cruiseRelease=Join-Path $cruiseRoot 'release\cruise-1.5.0-20261129-candidate'
$cruisePreview=Join-Path $cruiseRoot 'preview\cruise-1.5.0'
New-Item -ItemType Directory -Path $cruiseRelease -Force | Out-Null
$cruiseArtifacts=@(
 @{Source='app\app\build\outputs\apk\debug\app-debug.apk';Name='Navigation-1.2.0-cruise.apk'},
 @{Source='traffic-pilot-bridge\dist\RedGreenPilot-3.0.0-LocalBridge-v2.apk';Name='RedGreenPilot-3.0.0-LocalBridge-v2.apk'},
 @{Source='amapnavi185\build-cruise-candidate\amapnavi185.ino.bin';Name='NaviRelay-185-1.5.0-cruise.bin'}
)
$cruiseFiles=@()
foreach($artifact in $cruiseArtifacts){
 $src=Join-Path $cruiseRoot $artifact.Source
 $dst=Join-Path $cruiseRelease $artifact.Name
 Copy-Item -LiteralPath $src -Destination $dst -Force
 $hash=(Get-FileHash -LiteralPath $src -Algorithm SHA256).Hash.ToLowerInvariant()
 if((Get-FileHash -LiteralPath $dst -Algorithm SHA256).Hash.ToLowerInvariant() -ne $hash){throw 'Candidate copy mismatch'}
 $cruiseFiles+=@{file=$artifact.Name;sha256=$hash;bytes=(Get-Item -LiteralPath $dst).Length}
}
$cruiseBridge=Get-Content -LiteralPath (Join-Path $cruiseRoot 'traffic-pilot-bridge\build-report-v2.json') -Raw | ConvertFrom-Json
if(($cruiseFiles|Where-Object{$_.file -like 'RedGreen*'}).sha256 -ne $cruiseBridge.candidate_sha256){throw 'Bridge candidate mismatch'}
$cruiseGps=Get-Content -LiteralPath (Join-Path $cruiseRoot 'tools\build\cruise-speed\cruise-speed-vectors.json') -Raw | ConvertFrom-Json
$cruiseWire=Get-Content -LiteralPath (Join-Path $cruiseRoot 'tools\build\traffic-pilot-policy\policy-vectors.json') -Raw | ConvertFrom-Json
if($cruiseGps.tests.failures -ne 0 -or $cruiseWire.tests.failures -ne 0){throw 'Host tests failed'}
$cruiseCopies=@{
 'traffic-pilot-bridge\build-report-v2.json'='bridge-build-validation.json';
 'traffic-pilot-bridge\host-test-report-v2.json'='bridge-host-tests.json';
 'tools\build\cruise-speed\cruise-speed-vectors.json'='gps-tests-vectors.json';
 'tools\build\traffic-pilot-policy\policy-vectors.json'='wire-tests-vectors.json';
 'amapnavi185\build-cruise-candidate\validation.json'='receiver-validation.json'
}
foreach($key in $cruiseCopies.Keys){Copy-Item -LiteralPath (Join-Path $cruiseRoot $key) -Destination (Join-Path $cruiseRelease $cruiseCopies[$key]) -Force}
$cruiseSources=@('app\app\src\main\AndroidManifest.xml','app\app\src\main\java\com\example\myapplication\MainActivity.kt','app\app\src\main\java\com\example\myapplication\NaviRelayService.kt','app\app\src\main\java\com\example\myapplication\CruiseSpeedPolicy.kt','app\app\src\main\java\com\example\myapplication\AndroidCruiseSpeedTracker.kt','app\app\src\main\java\com\example\myapplication\TrafficPilotPolicy.kt','app\app\src\main\java\com\example\myapplication\TrafficPilotDecoder.kt','app\app\src\main\java\com\example\myapplication\TrafficPilotWireBudget.kt','amapnavi185\amapnavi185.ino','amapnavi185\ui_round.cpp','amapnavi185\cruise_policy.h')
$cruiseHashes=foreach($source in $cruiseSources){@{file=$source;sha256=(Get-FileHash -LiteralPath (Join-Path $cruiseRoot $source) -Algorithm SHA256).Hash.ToLowerInvariant()}}
$cruiseSummary='候选编译完成：手机 1.2.0-cruise、桥接 v2、1.85 固件 1.5.0-cruise。18 项 GPS 与 63 项协议主机测试、47 项桥接断言、69 项接收端断言通过；界面及硬件数据尚待实机联调。'
$cruiseHtml=Get-Content -LiteralPath (Join-Path $cruisePreview 'index.html') -Raw
$cruiseHtml=$cruiseHtml.Replace('<p id="verification" class="note">构建与测试进行中。</p>','<p id="verification" class="note">'+$cruiseSummary+'</p>')
$cruiseHtml=$cruiseHtml.Replace('</main>','<p class="note">手机后台服务若被系统杀死，需要重新打开 Navigation 恢复巡航 GPS；限速/读秒受原服务账号与路段覆盖影响。当前关机长按开关沿用旧配置，未新增关机行为。</p></main>')
$utf8=New-Object System.Text.UTF8Encoding($false)
[IO.File]::WriteAllText((Join-Path $cruiseRelease 'preview.html'),$cruiseHtml,$utf8)
[IO.File]::WriteAllText((Join-Path $cruisePreview 'candidate.html'),$cruiseHtml,$utf8)
$cruiseReport=[ordered]@{
 date='2026-11-29';project=$cruiseRoot;stage='candidate-not-installed-or-flashed';artifacts=$cruiseFiles;
 requirements=@('GPS speed without active navigation','Independent traffic light countdown','Short power/BOOT press toggles main/cruise','Road speed limit and 2-second sustained overspeed visual reminder');
 behaviors=@{speed_unknown='--';speed_zero='0';gps_max_age_ms=3000;limit_max_age_ms=5000;light_max_age_ms=5000;short_press_ms='30..899';double_press='two page switches, no reboot';power_long_hold='preserved existing kPowerOff=false';overspeed='speed > valid limit for 2000ms, clear when <=limit or input invalid';speed_limit_source='fresh active-navigation AMap limit, else fresh SDK CrossTli.spdLimit';phone_location='explicit precise permission and foreground location service; restart after system kill requires reopening app'};
 validation=@{app_build='passed';gps_host_tests=$cruiseGps.tests;wire_host_tests=$cruiseWire.tests;bridge_assertions=47;receiver_assertions=69;browser=@('main/cruise switch','double short press','overspeed red','zero speed','GPS unknown','limit unknown','lamp expiry independent','390px no overflow','no console errors')};
 source_hashes=$cruiseHashes;preview='preview.html';deployment_performed=$false;
 unverified=@('Physical power button and screen','Real GPS and screen-off behavior','Native SDK/account limit availability','Actual road limit validity and intersection countdown','Phone and receiver identity/layout before deployment')
}
[IO.File]::WriteAllText((Join-Path $cruiseRelease 'manifest.json'),($cruiseReport|ConvertTo-Json -Depth 10),$utf8)
$cruiseFiles|ConvertTo-Json -Depth 4
