param()
$ErrorActionPreference='Stop'
$appRoot=Split-Path -Parent $PSScriptRoot
$cache='C:\Users\Administrator\.gradle'
$java='C:\JDK17\bin\java.exe'
$compiler=Get-ChildItem -LiteralPath (Join-Path $cache 'wrapper\dists') -Recurse -Filter 'kotlin-compiler-embeddable-*.jar' | Sort-Object FullName -Descending | Select-Object -First 1
$junit=Get-ChildItem -LiteralPath (Join-Path $cache 'caches\modules-2\files-2.1\junit\junit') -Recurse -Filter 'junit-4.13.2.jar' | Select-Object -First 1
$hamcrest=Get-ChildItem -LiteralPath (Join-Path $cache 'caches\modules-2\files-2.1\org.hamcrest\hamcrest-core') -Recurse -Filter 'hamcrest-core-1.3.jar' | Select-Object -First 1
if(!$compiler -or !$junit -or !$hamcrest){throw 'Existing local test dependencies are unavailable; no installation performed.'}
$lib=Split-Path -Parent $compiler.FullName
$stdlib=Get-ChildItem -LiteralPath $lib -Filter 'kotlin-stdlib-*.jar' | Where-Object{$_.Name -notmatch 'jdk|sources|common'} | Select-Object -First 1
$out=Join-Path $appRoot 'build\background-recovery-host'
$classes=Join-Path $out 'classes'
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$policy=Join-Path $appRoot 'app\src\main\java\com\example\myapplication\CruiseRecoveryPolicy.kt'
$test=Join-Path $appRoot 'app\src\test\java\com\example\myapplication\CruiseRecoveryPolicyTest.kt'
$classpath="$classes;$($stdlib.FullName);$($junit.FullName);$($hamcrest.FullName)"
& $java -cp "$lib\*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 11 -classpath $classpath -d $classes $policy $test
if($LASTEXITCODE -ne 0){throw 'Recovery policy compilation failed'}
$result=& $java -cp $classpath org.junit.runner.JUnitCore com.example.myapplication.CruiseRecoveryPolicyTest 2>&1
$exit=$LASTEXITCODE
$result | ForEach-Object { Write-Output $_ }
$utf8=New-Object System.Text.UTF8Encoding($false)
[IO.File]::WriteAllText((Join-Path $out 'junit.log'),($result -join "`n"),$utf8)
if($exit -ne 0 -or ($result -join "`n") -notmatch 'OK \(6 tests\)'){throw 'Recovery policy tests failed'}
$report=[ordered]@{tests=6;failures=0;production_policy_sha256=(Get-FileHash -LiteralPath $policy -Algorithm SHA256).Hash.ToLowerInvariant();scope='Actual production permission decision on host JVM; not Android lifecycle or OEM background execution';device_operations=$false}
[IO.File]::WriteAllText((Join-Path $out 'result.json'),($report|ConvertTo-Json),$utf8)
