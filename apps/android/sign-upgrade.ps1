# Sign an unsigned APK for direct upgrades from the v0.1.0 distribution.
# The old keystore and rotation lineage are release inputs and stay outside Git.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ApkSigner,
    [Parameter(Mandatory)][string]$UnsignedApk,
    [Parameter(Mandatory)][string]$OutputApk,
    [Parameter(Mandatory)][string]$Lineage,
    [string]$LegacyKeyStore = (Join-Path $env:USERPROFILE '.android/debug.keystore')
)

$ErrorActionPreference = 'Stop'
$inputPath = (Resolve-Path -LiteralPath $UnsignedApk).Path
$outputPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputApk)
if ($outputPath -eq $inputPath) { throw 'Choose a separate output APK.' }
foreach ($name in 'LINKSPACE_LEGACY_PASSWORD', 'LINKSPACE_RELEASE_STORE_FILE',
                  'LINKSPACE_RELEASE_STORE_PASSWORD', 'LINKSPACE_RELEASE_KEY_ALIAS', 'LINKSPACE_RELEASE_KEY_PASSWORD') {
    if (![Environment]::GetEnvironmentVariable($name)) { throw "Missing $name" }
}

$legacy = @('--ks', $LegacyKeyStore, '--ks-key-alias', 'androiddebugkey',
            '--ks-pass', 'env:LINKSPACE_LEGACY_PASSWORD', '--key-pass', 'env:LINKSPACE_LEGACY_PASSWORD')
$release = @('--ks', $env:LINKSPACE_RELEASE_STORE_FILE, '--ks-key-alias', $env:LINKSPACE_RELEASE_KEY_ALIAS,
             '--ks-pass', 'env:LINKSPACE_RELEASE_STORE_PASSWORD', '--key-pass', 'env:LINKSPACE_RELEASE_KEY_PASSWORD')
$candidate = Join-Path (Split-Path $outputPath) ("sign-" + [guid]::NewGuid() + '.apk')
$upgradeLineage = [IO.Path]::ChangeExtension($candidate, '.lineage')
try {
    # Android checks both data continuity and ownership of AndroidX's
    # DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION on a direct v0.1.0 update.
    & $ApkSigner lineage --in $Lineage --out $upgradeLineage --signer @legacy --set-installed-data true --set-permission true
    if ($LASTEXITCODE -ne 0) { throw 'Could not prepare the upgrade lineage.' }
    & $ApkSigner sign --rotation-min-sdk-version 28 --lineage $upgradeLineage --v4-signing-enabled false --out $candidate @legacy --next-signer @release $inputPath
    if ($LASTEXITCODE -ne 0) { throw 'Signing failed.' }
    $oldCert = 'd58bebd445a60036a4fa614c306366119eb82912e5119c3ded3cd03d8deb36f8'
    $oldReport = & $ApkSigner verify --min-sdk-version 26 --max-sdk-version 27 --print-certs $candidate
    if ($LASTEXITCODE -ne 0 -or $oldReport -notcontains "Signer #1 certificate SHA-256 digest: $oldCert") {
        throw 'The APK must match the original v0.1.0 signer on API 26 and 27.'
    }
    $newReport = & $ApkSigner verify --min-sdk-version 28 --print-certs $candidate
    $releaseCert = 'c3231611976731e43bb128a393d04e7184fc56ef5f506d23062f0fe84709496c'
    if ($LASTEXITCODE -ne 0 -or $newReport -notcontains "Signer #1 certificate SHA-256 digest: $releaseCert") {
        throw 'Rotated signer verification failed on API 28 and newer.'
    }
    $report = & $ApkSigner lineage --in $candidate --print-certs --verbose
    if ($LASTEXITCODE -ne 0) { throw 'Could not verify the lineage in the signed APK.' }
    $firstSigner = ($report -join "`n") -split '(?m)^Signer #2 in lineage certificate DN:', 2
    if ($firstSigner[0] -notmatch "(?m)^Signer #1 in lineage certificate SHA-256 digest: $oldCert$" -or
        $firstSigner[0] -notmatch '(?m)^Has installed data capability\s*: true$' -or
        $firstSigner[0] -notmatch '(?m)^Has permission capability\s*: true$') {
        throw 'The signed APK cannot inherit both v0.1.0 app data and signature permissions.'
    }
    Move-Item -LiteralPath $candidate -Destination $outputPath -Force
    Write-Output "Verified upgrade APK: $outputPath"
} finally {
    if (Test-Path -LiteralPath $candidate) { Remove-Item -LiteralPath $candidate }
    if (Test-Path -LiteralPath $upgradeLineage) { Remove-Item -LiteralPath $upgradeLineage }
}
