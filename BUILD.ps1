param(
    [ValidateSet('App','Firmware185','Firmware175','Checks','Bridge','Harmony','HarmonyChecks')]
    [string]$Target='App',
    [switch]$Unsigned
)
$ErrorActionPreference='Stop'
$projectRoot=$PSScriptRoot
$buildAlias=$null
if($Target -eq 'Firmware185' -or $Target -eq 'Firmware175') {
 if(Test-Path -LiteralPath 'R:\'){throw 'R: is occupied; refusing to replace an existing drive.'}
 & subst.exe R: $projectRoot
 if($LASTEXITCODE -ne 0){throw 'Could not create temporary compiler path alias.'}
 $buildAlias='R:'
 $projectRoot='R:\'
}
try {
switch($Target){
 'App' {
  $env:JAVA_HOME='C:\Users\Administrator\scoop\apps\openjdk21\current'
  $env:ANDROID_HOME='F:\AndroidStudio\SDK'
  Push-Location (Join-Path $projectRoot 'app')
  try { & .\gradlew.bat -p (Join-Path $projectRoot 'app') :app:assembleDebug --console=plain --no-configuration-cache --max-workers=4; if($LASTEXITCODE -ne 0){throw 'Android build failed'} } finally {Pop-Location}
 }
 'Firmware185' {
  $sketch=Join-Path $projectRoot 'amapnavi185'
  & arduino-cli compile --jobs 4 --fqbn 'esp32:esp32:esp32s3:FlashSize=16M,PSRAM=opi,PartitionScheme=app3M_fat9M_16MB,CDCOnBoot=cdc,USBMode=hwcdc,FlashMode=qio' --build-path (Join-Path $sketch 'build-migrated-work') --output-dir (Join-Path $sketch 'build-migrated-output') $sketch
  if($LASTEXITCODE -ne 0){throw 'Receiver build failed'}
 }
 'Firmware175' {
  $sketch=Join-Path $projectRoot 'amapnavi175'
  & arduino-cli compile --jobs 4 --fqbn 'esp32:esp32:esp32s3:FlashSize=16M,PSRAM=opi,PartitionScheme=app3M_fat9M_16MB,CDCOnBoot=cdc,USBMode=hwcdc,FlashMode=qio' --build-path (Join-Path $sketch 'build-work') --output-dir (Join-Path $sketch 'build-output') $sketch
  if($LASTEXITCODE -ne 0){throw 'Receiver 1.75 build failed'}
 }
 'Checks' {
  & (Join-Path $projectRoot 'tools\test_traffic_pilot_policy.ps1'); if($LASTEXITCODE -ne 0){throw 'Policy checks failed'}
  & (Join-Path $projectRoot 'tools\test_cruise_speed.ps1'); if($LASTEXITCODE -ne 0){throw 'Cruise GPS checks failed'}
 }
 'Bridge' {
  Push-Location (Join-Path $projectRoot 'traffic-pilot-bridge')
  try { & python tools/build_bridge.py; if($LASTEXITCODE -ne 0){throw 'Bridge build failed'} } finally {Pop-Location}
 }
 'Harmony' {
  $buildProfile = Join-Path $projectRoot 'harmony\build-profile.json5'
  if (-not (Test-Path -LiteralPath $buildProfile)) {
   throw 'Missing harmony/build-profile.json5. Copy harmony/build-profile.json5.example to harmony/build-profile.json5 and configure signing in DevEco Studio.'
  }
  $harmonyTools='F:\harmony\command-line-tools'
  $hvigor=Join-Path $harmonyTools 'bin\hvigorw.bat'
  if(-not (Test-Path -LiteralPath $hvigor)){throw 'HarmonyOS hvigorw.bat not found at '+$hvigor}
  $env:DEVECO_SDK_HOME=Join-Path $harmonyTools 'sdk'
  $task=if($Unsigned){'default@PackageHap'}else{'assembleHap'}
  Push-Location (Join-Path $projectRoot 'harmony')
  try {
   & $hvigor --mode module -p module=entry@default -p product=default $task --no-daemon
   if($LASTEXITCODE -ne 0){throw 'HarmonyOS HAP build failed'}
  } finally {Pop-Location}
 }
 'HarmonyChecks' {
  $tests=Get-ChildItem -LiteralPath (Join-Path $projectRoot 'tools') -Filter 'test_harmony_*.cjs' | Sort-Object Name
  if($tests.Count -eq 0){throw 'No HarmonyOS host regression tests found.'}
  foreach($t in $tests){
   Write-Output ('Running '+$t.Name+' ...')
   & node $t.FullName
   if($LASTEXITCODE -ne 0){throw ('HarmonyOS test failed: '+$t.Name)}
  }
  Write-Output ('Passed '+$tests.Count+' HarmonyOS test suites.')
 }
}
Write-Output ('Completed '+$Target+' in '+$projectRoot+'; no device installation or flashing performed.')
} finally { if($buildAlias){ & subst.exe $buildAlias /D } }
