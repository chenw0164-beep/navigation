param([string]$OutputDirectory=(Join-Path $PSScriptRoot 'build\cruise-speed'))
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$java='C:\JDK17\bin\java.exe'
$cache='C:\Users\Administrator\.gradle'
$compiler=Get-ChildItem -LiteralPath (Join-Path $cache 'wrapper\dists') -Recurse -Filter 'kotlin-compiler-embeddable-*.jar' | Sort-Object FullName -Descending | Select-Object -First 1
$junit=Get-ChildItem -LiteralPath (Join-Path $cache 'caches\modules-2\files-2.1\junit\junit') -Recurse -Filter 'junit-4.13.2.jar' | Select-Object -First 1
$hamcrest=Get-ChildItem -LiteralPath (Join-Path $cache 'caches\modules-2\files-2.1\org.hamcrest\hamcrest-core') -Recurse -Filter 'hamcrest-core-1.3.jar' | Select-Object -First 1
if(!$compiler -or !$junit -or !$hamcrest){throw 'Existing local Kotlin/JUnit runtime missing; no tool installation performed.'}
$lib=Split-Path -Parent $compiler.FullName
$stdlib=Get-ChildItem -LiteralPath $lib -Filter 'kotlin-stdlib-*.jar' | Where-Object{$_.Name -notmatch 'jdk|sources|common'} | Select-Object -First 1
$classes=Join-Path $OutputDirectory 'classes'
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$policy=Join-Path $root 'app\app\src\main\java\com\example\myapplication\CruiseSpeedPolicy.kt'
$test=Join-Path $root 'app\app\src\test\java\com\example\myapplication\CruiseSpeedPolicyTest.kt'
$vectors=Join-Path $PSScriptRoot 'CruiseSpeedVectors.kt'
$classpath="$classes;$($stdlib.FullName);$($junit.FullName);$($hamcrest.FullName)"
& $java -cp "$lib\*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 11 -classpath $classpath -d $classes $policy $test $vectors
if($LASTEXITCODE -ne 0){throw 'Cruise production policy host compilation failed'}
$sha=(Get-FileHash -LiteralPath $policy -Algorithm SHA256).Hash.ToLowerInvariant()
$report=Join-Path $OutputDirectory 'cruise-speed-vectors.json'
& $java -cp $classpath com.example.myapplication.CruiseSpeedVectors $report $sha
if($LASTEXITCODE -ne 0){throw 'Cruise policy checks failed'}
$result=Get-Content -LiteralPath $report -Raw | ConvertFrom-Json
if($result.tests.failures -ne 0 -or $result.production_policy_sha256 -ne $sha){throw 'Cruise policy report mismatch'}
Write-Output "Validated actual-policy report: $report"
