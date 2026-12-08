#Requires -Version 7.2
[CmdletBinding()]
param(
    [string] $SourceRoot = (Join-Path $PSScriptRoot 'src\main'),
    [string] $OutputPath = (Join-Path $PSScriptRoot 'build\DotWake.apk')
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

function Invoke-BuildTool {
    param([string] $Executable, [string[]] $ToolArgs)

    & $Executable @ToolArgs
    if ($LASTEXITCODE -ne 0) {
        throw "$(Split-Path -Leaf $Executable) failed with exit code $LASTEXITCODE."
    }
}

$project = (Get-Item -LiteralPath $PSScriptRoot).FullName
$toolchain = Join-Path $project 'toolchain'
$jdkBin = Join-Path $toolchain 'jdk\jdk-21.0.13.1+2\bin'
$sdk = Join-Path $toolchain 'platform\android-36\android.jar'
$buildTools = Join-Path $toolchain 'build-tools\android-16'
$java = Join-Path $jdkBin 'java.exe'
$javac = Join-Path $jdkBin 'javac.exe'
$jar = Join-Path $jdkBin 'jar.exe'
$keytool = Join-Path $jdkBin 'keytool.exe'
$aapt2 = Join-Path $buildTools 'aapt2.exe'
$d8 = Join-Path $toolchain 'deps\r8-9.5.34.jar'
$zipalign = Join-Path $buildTools 'zipalign.exe'
$apksigner = Join-Path $buildTools 'lib\apksigner.jar'
$python = (Get-Command python.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
$apkAppender = Join-Path $project 'append-apk.py'
foreach ($tool in @($sdk, $java, $javac, $jar, $keytool, $aapt2, $d8, $zipalign, $apksigner, $apkAppender)) {
    if (-not (Test-Path -LiteralPath $tool -PathType Leaf)) { throw "Missing toolchain file: $tool" }
}

$source = (Get-Item -LiteralPath $SourceRoot).FullName
$manifest = Join-Path $source 'AndroidManifest.xml'
$res = Join-Path $source 'res'
$javaDir = Join-Path $source 'java'
$assets = Join-Path $source 'assets'
$jniLibs = Join-Path $source 'jniLibs'
$dependencyDir = Join-Path $source 'libs'
$dependencies = @()
if (Test-Path -LiteralPath $dependencyDir -PathType Container) {
    $dependencies = @(Get-ChildItem -LiteralPath $dependencyDir -Filter '*.jar' -File | Sort-Object FullName | Select-Object -ExpandProperty FullName)
}
[xml] $manifestXml = Get-Content -LiteralPath $manifest -Raw
$minSdk = $manifestXml.manifest.'uses-sdk'.GetAttribute('minSdkVersion', 'http://schemas.android.com/apk/res/android')
if ($minSdk -notmatch '^\d+$') { throw 'Set a numeric android:minSdkVersion in AndroidManifest.xml.' }
$sources = @(Get-ChildItem -LiteralPath $javaDir -Filter '*.java' -File -Recurse | Sort-Object FullName)
if ($sources.Count -eq 0) { throw "No Java sources found in $javaDir." }

$artifact = [IO.Path]::GetFullPath($OutputPath, (Get-Location).Path)
if ([IO.Path]::GetExtension($artifact) -ine '.apk') { throw 'OutputPath must end in .apk.' }
$build = New-Item -ItemType Directory -Force -Path (Join-Path $project 'build')
$stagePath = Join-Path $build.FullName ('stage-' + [guid]::NewGuid().ToString('N'))
$stage = New-Item -ItemType Directory -Path $stagePath
$gen = (New-Item -ItemType Directory -Path (Join-Path $stage.FullName 'generated')).FullName
$classes = (New-Item -ItemType Directory -Path (Join-Path $stage.FullName 'classes')).FullName
$dex = (New-Item -ItemType Directory -Path (Join-Path $stage.FullName 'dex')).FullName
$compiled = Join-Path $stage.FullName 'resources.zip'
$classArchive = Join-Path $stage.FullName 'classes.jar'
$unsigned = Join-Path $stage.FullName 'unsigned.apk'
$aligned = Join-Path $stage.FullName 'aligned.apk'
$signed = Join-Path $stage.FullName 'signed.apk'

$keyDir = (New-Item -ItemType Directory -Force -Path (Join-Path $project 'signing')).FullName
$keystore = Join-Path $keyDir 'dot-wake-local.p12'
$secretFile = Join-Path $keyDir 'dot-wake-local.dpapi'
$keyLock = $null
$previousSignEnv = [Environment]::GetEnvironmentVariable('DOTWAKE_LOCAL_KEY_PASSWORD', 'Process')
$newSecretBytes = $null
try {
    if (Test-Path -LiteralPath $res -PathType Container) {
        Invoke-BuildTool $aapt2 @('compile', '--dir', $res, '-o', $compiled)
    }
    $linkArgs = @('link', '-o', $unsigned, '-I', $sdk, '--manifest', $manifest, '--java', $gen)
    if (Test-Path -LiteralPath $assets -PathType Container) { $linkArgs += @('-A', $assets, '-0', 'onnx', '-0', 'txt', '-0', 'phone') }
    if (Test-Path -LiteralPath $compiled -PathType Leaf) { $linkArgs += $compiled }
    Invoke-BuildTool $aapt2 $linkArgs

    $sourceFiles = @($sources.FullName) + @(Get-ChildItem -LiteralPath $gen -Filter '*.java' -File -Recurse | Select-Object -ExpandProperty FullName)
    $classpath = (@($sdk) + $dependencies) -join [IO.Path]::PathSeparator
    Invoke-BuildTool $javac (@('-encoding', 'UTF-8', '--release', '8', '-Xlint:-options', '-classpath', $classpath, '-d', $classes) + $sourceFiles)
    Invoke-BuildTool $jar @('--create', '--file', $classArchive, '-C', $classes, '.')
    Invoke-BuildTool $java (@('-cp', $d8, 'com.android.tools.r8.D8', '--release', '--lib', $sdk, '--min-api', $minSdk, '--output', $dex, $classArchive) + $dependencies)
    Invoke-BuildTool $python @($apkAppender, $unsigned, $dex, $jniLibs)
    Invoke-BuildTool $zipalign @('-P', '16', '-f', '4', $unsigned, $aligned)

    $keyLock = [IO.File]::Open((Join-Path $keyDir 'signing.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
    if (Test-Path -LiteralPath $keystore -PathType Leaf) {
        if (-not (Test-Path -LiteralPath $secretFile -PathType Leaf)) { throw 'The signing key exists but its DPAPI password file is missing.' }
        $newSecretBytes = [Security.Cryptography.ProtectedData]::Unprotect(
            [IO.File]::ReadAllBytes($secretFile), $null, [Security.Cryptography.DataProtectionScope]::CurrentUser)
    }
    else {
        $newSecretBytes = [Text.Encoding]::ASCII.GetBytes([Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32)))
        $protected = [Security.Cryptography.ProtectedData]::Protect($newSecretBytes, $null, [Security.Cryptography.DataProtectionScope]::CurrentUser)
        [IO.File]::WriteAllBytes($secretFile, $protected)
    }
    [Environment]::SetEnvironmentVariable('DOTWAKE_LOCAL_KEY_PASSWORD', [Text.Encoding]::ASCII.GetString($newSecretBytes), 'Process')
    if (-not (Test-Path -LiteralPath $keystore -PathType Leaf)) {
        Invoke-BuildTool $keytool @('-genkeypair', '-storetype', 'PKCS12', '-keystore', $keystore, '-alias', 'dotwake',
            '-storepass:env', 'DOTWAKE_LOCAL_KEY_PASSWORD', '-keyalg', 'RSA', '-keysize', '3072', '-validity', '10000', '-dname', 'CN=Dot Wake Local')
    }

    Invoke-BuildTool $java @('-jar', $apksigner, 'sign', '--ks', $keystore, '--ks-key-alias', 'dotwake',
        '--ks-pass', 'env:DOTWAKE_LOCAL_KEY_PASSWORD', '--out', $signed, $aligned)
    Invoke-BuildTool $java @('-jar', $apksigner, 'verify', '--verbose', $signed)
    Invoke-BuildTool $zipalign @('-c', '-P', '16', '4', $signed)
    [void](New-Item -ItemType Directory -Force -Path (Split-Path -Parent $artifact))
    Copy-Item -LiteralPath $signed -Destination $artifact -Force
    Get-FileHash -LiteralPath $artifact -Algorithm SHA256
}
finally {
    [Environment]::SetEnvironmentVariable('DOTWAKE_LOCAL_KEY_PASSWORD', $previousSignEnv, 'Process')
    if ($newSecretBytes) { [Array]::Clear($newSecretBytes) }
    if ($keyLock) { $keyLock.Dispose() }
    $resolvedStage = (Resolve-Path -LiteralPath $stage.FullName -ErrorAction SilentlyContinue).Path
    if ($resolvedStage -and (Split-Path -Parent $resolvedStage) -ieq $build.FullName -and
        (Split-Path -Leaf $resolvedStage) -match '^stage-[0-9a-f]{32}$') {
        Remove-Item -LiteralPath $resolvedStage -Recurse -Force
    }
}
