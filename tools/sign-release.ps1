# Run after :app:assembleRelease on the Windows signing machine.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$inputDir = Join-Path $root 'app/build/outputs/apk/release'
$storeDir = Join-Path $HOME '.android/tavern-player-release'
$expectedCert = '3b9ace25a412d68ee09bcd076e94ad9748ceec962e2977ad2d9fb9fad2664c4c'

$metadata = Get-Content -Raw -LiteralPath (Join-Path $inputDir 'output-metadata.json') | ConvertFrom-Json
if ($metadata.variantName -ne 'release' -or $metadata.elements.Count -ne 1) {
    throw 'Expected one release APK. Run :app:assembleRelease first.'
}
$artifact = $metadata.elements[0]
$version = $artifact.versionName
if ($version -notmatch '^\d+\.\d+\.\d+$') { throw "Unexpected version: $version" }
$unsigned = Join-Path $inputDir $artifact.outputFile
$info = & aapt dump badging $unsigned
$identity = "package: name='io.github.zvensmoluya.tavernplayer.app' versionCode='$($artifact.versionCode)' versionName='$version'"
if ($LASTEXITCODE -ne 0 -or !$info[0].StartsWith($identity) -or $info -match '^application-debuggable') {
    throw 'Unexpected application ID, version or debuggable build.'
}
& zipalign -c -P 16 4 $unsigned
if ($LASTEXITCODE -ne 0) { throw 'APK alignment check failed.' }

$outputDir = Join-Path $root "build/release/v$version"
$null = New-Item -ItemType Directory -Force -Path $outputDir
$fileName = "tavern-player-$version.apk"
$apk = Join-Path $outputDir $fileName
if (Test-Path -LiteralPath $apk) { throw "Move the previous artifact before signing again: $apk" }

# The password stays out of Gradle, command arguments and shell history.
$password = Get-Content -Raw -LiteralPath (Join-Path $storeDir 'password.dpapi') | ConvertTo-SecureString
$credential = [PSCredential]::new('tavern-player', $password)
$credential.GetNetworkCredential().Password | & apksigner sign --ks (Join-Path $storeDir 'release.p12') --ks-key-alias tavern-player --ks-pass stdin --v4-signing-enabled false --out $apk $unsigned
if ($LASTEXITCODE -ne 0) { throw 'Signing failed.' }
$verification = & apksigner verify --verbose --print-certs $apk
if ($LASTEXITCODE -ne 0 -or !($verification -match "certificate SHA-256 digest: $expectedCert$")) {
    throw 'Release signature verification failed. Do not distribute this file.'
}
$hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $apk).Hash.ToLowerInvariant()
"$hash  $fileName" | Set-Content -Encoding Ascii -LiteralPath (Join-Path $outputDir 'SHA256SUMS.txt')
$verification
Write-Output "$apk (SHA-256 $hash)"
