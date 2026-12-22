$ErrorActionPreference = "Stop"

$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$previousDevVersionCode = $env:WEARTAK_DEV_VERSION_CODE
Push-Location $projectRoot
try {
    $githubRepository = "aegorsuch/weartak-plugin-tak-gpt"
    gh auth status --hostname github.com
    if ($LASTEXITCODE -ne 0) {
        throw "Sign in to GitHub CLI with release-write access to $githubRepository."
    }

    $sourceSha = (git rev-parse HEAD).Trim()
    if ($LASTEXITCODE -ne 0 -or $sourceSha -notmatch "^[0-9a-f]{40,64}$") {
        throw "Could not determine current source commit."
    }
    if (@(git status --porcelain --untracked-files=all).Count -ne 0) {
        throw "Development publication requires a clean committed worktree."
    }

    gh api "repos/$githubRepository/commits/$sourceSha" --silent
    if ($LASTEXITCODE -ne 0) {
        throw "Current commit must exist on the GitHub mirror before publishing a development APK."
    }

    $devVersionCode = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds() - 1577836800
    if ($devVersionCode -lt 1 -or $devVersionCode -gt 2100000000) {
        throw "Current time cannot be represented as a development version code."
    }
    $env:WEARTAK_DEV_VERSION_CODE = [string]$devVersionCode
    .\gradlew.bat --no-daemon :app:assembleDebug
    if ($LASTEXITCODE -ne 0) {
        throw "Local debug build failed."
    }

    $apkDirectory = Join-Path $projectRoot "app\build\outputs\apk\debug"
    $apks = @(Get-ChildItem -Path $apkDirectory -Filter "*.apk" -File)
    if ($apks.Count -ne 1) {
        throw "Expected exactly one local debug APK in $apkDirectory."
    }

    $metadataPath = Join-Path $apkDirectory "output-metadata.json"
    $metadata = Get-Content -Raw -Path $metadataPath | ConvertFrom-Json
    if ($metadata.applicationId -ne "com.weartak.plugin.takgpt.dev" -or
            $metadata.variantName -ne "debug" -or $metadata.elements.Count -ne 1) {
        throw "Gradle metadata does not describe exactly one debug APK."
    }
    $fullVersion = [string]$metadata.elements[0].versionName
    $version = ($fullVersion -split "\+", 2)[0]
    $versionCode = [int]$metadata.elements[0].versionCode
    if ($fullVersion -notmatch "^[0-9A-Za-z._+-]+$" -or
            $version -notmatch "^[0-9A-Za-z._-]+$" -or $versionCode -ne $devVersionCode) {
        throw "Invalid debug APK version metadata."
    }
    $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { $env:ANDROID_SDK_ROOT }
    if (-not $sdk) { throw "ANDROID_HOME or ANDROID_SDK_ROOT is required to verify the APK." }
    $buildTools = Get-ChildItem -LiteralPath (Join-Path $sdk "build-tools") -Directory |
        Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } |
        Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
    if (-not $buildTools) { throw "Android build tools are required to verify the APK." }
    $apksigner = Join-Path $buildTools.FullName "apksigner.bat"
    $aapt = Join-Path $buildTools.FullName "aapt.exe"
    $signatures = @(& $apksigner verify --print-certs $apks[0].FullName)
    if ($LASTEXITCODE -ne 0) { throw "APK signature verification failed." }
    $signers = @($signatures | Where-Object { $_ -match '^Signer #[0-9]+ certificate SHA-256 digest: ' })
    if ($signers.Count -ne 1 -or $signers[0] -notmatch
            '^Signer #1 certificate SHA-256 digest: a3ed63aa088d53fcd0b5e3f2dabeda4cf06775bbaa0b5d29e4d4a286a16d4830$') {
        throw "APK is not signed with the approved WearTAK Dev certificate."
    }
    $badging = @(& $aapt dump badging $apks[0].FullName)
    if ($LASTEXITCODE -ne 0 -or
            -not ($badging | Where-Object {
                $_ -match "^package: name='com\.weartak\.plugin\.takgpt\.dev' versionCode='$versionCode' versionName='$([regex]::Escape($fullVersion))'(?:\s|$)"
            }) -or
            -not ($badging | Where-Object { $_ -match "^native-code: .*'armeabi-v7a'" }) -or
            -not ($badging | Where-Object { $_ -match '^application-debuggable(?:\s|$)' })) {
        throw "APK package, version, debug flag or watch ABI is invalid."
    }
    if ((git rev-parse HEAD).Trim() -ne $sourceSha -or @(git status --porcelain --untracked-files=all).Count -ne 0) {
        throw "Source changed during the development build."
    }
    $shortSha = $sourceSha.Substring(0, 8)
    $stamp = [DateTime]::UtcNow.ToString("yyyyMMdd-HHmmss")
    $nonce = [Guid]::NewGuid().ToString("N").Substring(0, 6)
    $tag = "tak-gpt-dev-$stamp-$shortSha-$nonce"
    $assetName = "WearTAK-Plugin-TAK-GPT-$version-dev-$stamp-$shortSha.apk"
    $uploadDirectory = Join-Path $projectRoot "app\build\outputs\dev-release"
    New-Item -ItemType Directory -Path $uploadDirectory -Force | Out-Null
    $assetPath = Join-Path $uploadDirectory $assetName
    Copy-Item -Path $apks[0].FullName -Destination $assetPath

    $digest = (Get-FileHash -Path $assetPath -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($digest -ne (Get-FileHash -Path $apks[0].FullName -Algorithm SHA256).Hash.ToLowerInvariant()) {
        throw "APK changed while preparing the upload."
    }
    $checksumPath = Join-Path $uploadDirectory "SHA256SUMS"
    Set-Content -Path $checksumPath -Value "$digest  $assetName" -Encoding ascii

    $notesPath = Join-Path $uploadDirectory "$tag-notes.txt"
    @(
        "Development-only APK built locally with the WearTAK Dev signing key."
        "Not production-signed; use only with a compatible WearTAK development host."
        ""
        "Source commit: $sourceSha"
        "SDK sources and notices: https://github.com/$githubRepository/blob/$sourceSha/SDK_SOURCES.md"
        "Local worktree was clean during the build."
        "APK version: $version"
        "SHA256: $digest"
    ) | Set-Content -Path $notesPath -Encoding utf8

    gh release create $tag $assetPath $checksumPath `
        --repo $githubRepository `
        --target $sourceSha `
        --prerelease `
        --title "TAK GPT development build $version ($shortSha)" `
        --notes-file $notesPath
    if ($LASTEXITCODE -ne 0) {
        throw "GitHub development prerelease upload failed."
    }

    $verificationDirectory = Join-Path ([System.IO.Path]::GetTempPath()) ("tak-gpt-verify-" + [Guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Path $verificationDirectory | Out-Null
    try {
        gh release download $tag --repo $githubRepository --pattern $assetName --dir $verificationDirectory
        if ($LASTEXITCODE -ne 0) {
            throw "Release was created, but the APK download could not be verified. Check GitHub before retrying."
        }
        $downloaded = Join-Path $verificationDirectory $assetName
        if (-not (Test-Path -LiteralPath $downloaded) -or
                (Get-FileHash -LiteralPath $downloaded -Algorithm SHA256).Hash.ToLowerInvariant() -ne $digest) {
            throw "Release was created, but the uploaded APK hash does not match. Check GitHub before retrying."
        }
    } finally {
        if (Test-Path -LiteralPath $verificationDirectory) {
            Remove-Item -LiteralPath $verificationDirectory -Recurse -Force
        }
    }
    Write-Output "Published development prerelease: $tag"
}
finally {
    Pop-Location
    $env:WEARTAK_DEV_VERSION_CODE = $previousDevVersionCode
}
