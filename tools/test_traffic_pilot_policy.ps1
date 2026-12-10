param(
    [string]$OutputDirectory = (Join-Path $PSScriptRoot 'build\traffic-pilot-policy'),
    [string]$JavaExecutable = 'C:\JDK17\bin\java.exe',
    [string]$GradleWrapperCache = 'C:\Users\Administrator\.gradle\wrapper\dists',
    [string]$JsonRuntimeJar = '',
    [switch]$DownloadJsonRuntime
)

$ErrorActionPreference = 'Stop'
$pilotRoot = Split-Path -Parent $PSScriptRoot
$pilotSources = Join-Path $pilotRoot 'app\app\src\main\java\com\example\myapplication'
$pilotPolicy = Join-Path $pilotSources 'TrafficPilotPolicy.kt'
$pilotDecoder = Join-Path $pilotSources 'TrafficPilotDecoder.kt'
$pilotWireBudget = Join-Path $pilotSources 'TrafficPilotWireBudget.kt'
$pilotTests = Join-Path $pilotRoot 'app\app\src\test\java\com\example\myapplication\TrafficPilotPolicyTest.kt'
$pilotDecoderTests = Join-Path $PSScriptRoot 'TrafficPilotDecoderHostTest.kt'
$pilotWireTests = Join-Path $PSScriptRoot 'TrafficPilotWireBudgetHostTest.kt'
$pilotLimitTests = Join-Path $PSScriptRoot 'TrafficPilotSpeedLimitHostTest.kt'
$pilotVectors = Join-Path $PSScriptRoot 'TrafficPilotVectors.kt'
$pilotFixture = Join-Path $PSScriptRoot 'TrafficPilotPayloadFixture.java'
$pilotBridgePayload = Join-Path $pilotRoot 'traffic-pilot-bridge\src\com\navhud\trafficpilot\BridgePayload.java'
$pilotBeanStubs = Join-Path $pilotRoot 'traffic-pilot-bridge\compile-stubs\com\xlsyn\light\bean'

# Reuse local Gradle distribution dependencies. This runner neither resolves
# project plugins nor builds/deploys an Android application. The real JSON
# dependency may be fetched only with the explicit -DownloadJsonRuntime switch.
$pilotCompiler = Get-ChildItem -LiteralPath $GradleWrapperCache -Filter 'kotlin-compiler-embeddable-*.jar' -Recurse |
    Sort-Object FullName -Descending | Select-Object -First 1
$pilotJunit = Get-ChildItem -LiteralPath $GradleWrapperCache -Filter 'junit-4.13.2.jar' -Recurse |
    Select-Object -First 1
$pilotHamcrest = Get-ChildItem -LiteralPath $GradleWrapperCache -Filter 'hamcrest-core-1.3.jar' -Recurse |
    Select-Object -First 1
if (!$pilotJunit) {
    $pilotJunit = Get-ChildItem -LiteralPath 'C:\Users\Administrator\.gradle\caches\modules-2\files-2.1\junit\junit' -Filter 'junit-4.13.2.jar' -Recurse | Select-Object -First 1
}
if (!$pilotHamcrest) {
    $pilotHamcrest = Get-ChildItem -LiteralPath 'C:\Users\Administrator\.gradle\caches\modules-2\files-2.1\org.hamcrest\hamcrest-core' -Filter 'hamcrest-core-1.3.jar' -Recurse | Select-Object -First 1
}
if (!$pilotCompiler -or !$pilotJunit -or !$pilotHamcrest) {
    throw 'A local Kotlin compiler, JUnit 4.13.2 and Hamcrest 1.3 are required; no dependencies were installed.'
}
$pilotCompilerLib = Split-Path -Parent $pilotCompiler.FullName
$pilotStdlib = Get-ChildItem -LiteralPath $pilotCompilerLib -Filter 'kotlin-stdlib-*.jar' |
    Where-Object { $_.Name -notmatch 'jdk|sources|common' } | Select-Object -First 1
if (!$pilotStdlib) { throw 'Matching Kotlin runtime is missing from the compiler distribution.' }
$pilotClasses = Join-Path $OutputDirectory 'classes'
New-Item -ItemType Directory -Path $pilotClasses -Force | Out-Null
if (!$JsonRuntimeJar) { $JsonRuntimeJar = Join-Path $OutputDirectory 'dependencies\json-20240303.jar' }
if (!(Test-Path -LiteralPath $JsonRuntimeJar)) {
    if (!$DownloadJsonRuntime) {
        throw 'Real org.json runtime is missing. Supply -JsonRuntimeJar or explicitly use -DownloadJsonRuntime; Android stub methods are not valid tests.'
    }
    New-Item -ItemType Directory -Path (Split-Path -Parent $JsonRuntimeJar) -Force | Out-Null
    $pilotJsonUrl = 'https://maven-central.storage-download.googleapis.com/maven2/org/json/json/20240303/json-20240303.jar'
    & curl.exe --fail --location --silent --show-error --max-time 90 --output $JsonRuntimeJar $pilotJsonUrl
    if ($LASTEXITCODE -ne 0) { throw 'Downloading the pinned real org.json runtime failed.' }
    $pilotExpectedSha1 = & curl.exe --fail --location --silent --show-error --max-time 30 "$pilotJsonUrl.sha1"
    if ($LASTEXITCODE -ne 0 -or ($pilotExpectedSha1.Trim() -notmatch '^[a-fA-F0-9]{40}$')) {
        throw 'The published JSON artifact checksum could not be read.'
    }
    if ((Get-FileHash -LiteralPath $JsonRuntimeJar -Algorithm SHA1).Hash.ToLowerInvariant() -ne $pilotExpectedSha1.Trim().ToLowerInvariant()) {
        throw 'JSON artifact checksum mismatch.'
    }
}
$pilotRuntime = "$pilotClasses;$($pilotStdlib.FullName);$($pilotJunit.FullName);$($pilotHamcrest.FullName);$JsonRuntimeJar"
$pilotCompileClasspath = $pilotRuntime

$pilotJavaCompiler = Join-Path (Split-Path -Parent $JavaExecutable) 'javac.exe'
$pilotBeanSources = @(Get-ChildItem -LiteralPath $pilotBeanStubs -Filter '*.java' | Select-Object -ExpandProperty FullName)
& $pilotJavaCompiler -encoding UTF-8 --release 11 -d $pilotClasses $pilotBeanSources $pilotBridgePayload $pilotFixture
if ($LASTEXITCODE -ne 0) { throw 'Production bridge encoder fixture compilation failed.' }

& $JavaExecutable -cp "$pilotCompilerLib\*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler `
    -no-stdlib -no-reflect -jvm-target 11 -classpath $pilotCompileClasspath `
    -d $pilotClasses $pilotPolicy $pilotDecoder $pilotWireBudget $pilotTests $pilotDecoderTests $pilotWireTests $pilotLimitTests $pilotVectors
if ($LASTEXITCODE -ne 0) { throw 'Host Kotlin compilation failed.' }

$pilotSha = (Get-FileHash -LiteralPath $pilotPolicy -Algorithm SHA256).Hash.ToLowerInvariant()
$pilotDecoderSha = (Get-FileHash -LiteralPath $pilotDecoder -Algorithm SHA256).Hash.ToLowerInvariant()
$pilotJsonSha = (Get-FileHash -LiteralPath $JsonRuntimeJar -Algorithm SHA256).Hash.ToLowerInvariant()
$pilotReport = Join-Path $OutputDirectory 'policy-vectors.json'
& $JavaExecutable -cp $pilotRuntime com.example.myapplication.TrafficPilotVectors $pilotReport $pilotSha $pilotDecoderSha $pilotJsonSha
if ($LASTEXITCODE -ne 0) { throw 'Host policy tests/vector generation failed.' }
$pilotResult = Get-Content -LiteralPath $pilotReport -Raw | ConvertFrom-Json
if ($pilotResult.tests.failures -ne 0 -or $pilotResult.production_policy_sha256 -ne $pilotSha -or
    $pilotResult.production_decoder_sha256 -ne $pilotDecoderSha -or $pilotResult.json_runtime_sha256 -ne $pilotJsonSha) {
    throw 'Host policy report did not match the tested production source.'
}
Write-Output "Validated JSON report: $pilotReport"
