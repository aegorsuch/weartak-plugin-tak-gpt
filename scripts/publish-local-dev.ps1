$ErrorActionPreference = "Stop"

$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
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

    gh api "repos/$githubRepository/commits/$sourceSha" --silent
    if ($LASTEXITCODE -ne 0) {
        throw "Current commit must exist on the GitHub mirror before publishing a development APK."
    }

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
    if ($metadata.variantName -ne "debug" -or $metadata.elements.Count -ne 1) {
        throw "Gradle metadata does not describe exactly one debug APK."
    }
    $version = ([string]$metadata.elements[0].versionName -split "\+", 2)[0]
    if ($version -notmatch "^[0-9A-Za-z._-]+$") {
        throw "Invalid debug APK version name."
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
    $checksumPath = Join-Path $uploadDirectory "SHA256SUMS"
    Set-Content -Path $checksumPath -Value "$digest  $assetName" -Encoding ascii

    $worktreeDirty = [bool](@(git status --porcelain).Count)
    $notesPath = Join-Path $uploadDirectory "$tag-notes.txt"
    @(
        "Development-only APK built locally with the Android debug signing key."
        "Not production-signed; use only with a compatible WearTAK development host."
        ""
        "Source commit: $sourceSha"
        "Local worktree had uncommitted changes: $worktreeDirty"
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

    Write-Output "Published development prerelease: $tag"
}
finally {
    Pop-Location
}
