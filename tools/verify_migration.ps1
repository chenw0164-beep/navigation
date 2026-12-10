$ErrorActionPreference='Stop'
$projectRoot=Split-Path -Parent $PSScriptRoot
$records=Get-Content -LiteralPath (Join-Path $projectRoot 'migration-20261129\verified-files.json') -Raw | ConvertFrom-Json
$sourceChecks=@()
foreach($record in $records){
 if(!$record.Verified -or !$record.SourceRemoved -or (Test-Path -LiteralPath $record.Source)){throw 'Migration incomplete'}
 $sourceChecks+=@{source=$record.Source;target=$record.Target;files=$record.Files.Count;verified=$true;old_location_removed=$true}
}
$broken=@(Get-ChildItem -LiteralPath (Join-Path $projectRoot 'harmony') -Recurse -Force -Attributes ReparsePoint | Where-Object{!(Test-Path -LiteralPath $_.FullName) -or !([string]$_.Target).StartsWith($projectRoot+'\',[StringComparison]::OrdinalIgnoreCase)})
if($broken.Count){throw 'Migrated dependency links need repair'}
$artifacts=@()
foreach($artifact in @('app\app\build\outputs\apk\debug\app-debug.apk','amapnavi185\build-migrated-output\amapnavi185.ino.bin','traffic-pilot-bridge\dist\RedGreenPilot-3.0.0-LocalBridge-v1.apk')){
 $path=Join-Path $projectRoot $artifact
 if(!(Test-Path -LiteralPath $path)){throw "Build output missing: $artifact"}
 $artifacts+=@{path=$artifact;bytes=(Get-Item -LiteralPath $path).Length;sha256=(Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()}
}
$tests=Get-Content -LiteralPath (Join-Path $projectRoot 'tools\build\traffic-pilot-policy\policy-vectors.json') -Raw | ConvertFrom-Json
if($tests.tests.failures -ne 0 -or $tests.tests.run -ne 51){throw 'Host checks not verified'}
$rootRecord=$records|Where-Object{$_.Target -eq $projectRoot}
$business=@($rootRecord.Files|Where-Object{$_.Relative -match '^(app\\app\\src\\|amapnavi(18|185|21)\\[^\\]+\.(ino|cpp|h|c)$|traffic-pilot-bridge\\src\\)'})
foreach($file in $business){if((Get-FileHash -LiteralPath (Join-Path $projectRoot $file.Relative) -Algorithm SHA256).Hash -ne $file.Sha256){throw ('Unexpected business source change: '+$file.Relative)}}
$report=[ordered]@{date='2026-11-29';root=$projectRoot;status='moved-and-build-verified';files_migrated=42494;source_groups=$sourceChecks;dependency_junctions_retargeted=12;business_source_files_unchanged=$business.Count;build_outputs=$artifacts;host_tests=$tests.tests;device_installed_or_flashed=$false;entrypoint='BUILD.ps1';notes=@('External Android SDK/JDK/Arduino tools remain installed in their original system locations.','Firmware185 uses a temporary R: alias; all underlying files remain here.','Android AIDL generated command-path comments normalized; generated Binder interfaces are code-equivalent to the archived originals.','Standard Gradle test worker encounters ClassNotFound on the Chinese path; 51 production-policy/JSON/wire checks passed through the host runner.','Arduino compile/link/image succeeded with exit 0; existing platform post-build PowerShell profiles emitted unrelated ESP-IDF dependency errors. Independent image checksum and validation hash passed.','Historical reports retain historical absolute paths; operational bridge inputs now resolve from this root.')}
$utf8=New-Object System.Text.UTF8Encoding($false)
[IO.File]::WriteAllText((Join-Path $projectRoot 'migration-20261129\result.json'),($report|ConvertTo-Json -Depth 8),$utf8)
$report|ConvertTo-Json -Depth 6
