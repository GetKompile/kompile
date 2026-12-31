<#
.SYNOPSIS
    Kompile Installer for Windows.

.DESCRIPTION
    Downloads, verifies (SHA-256), and installs Kompile into %USERPROFILE%\.kompile
    and adds %USERPROFILE%\.kompile\bin to your user PATH.

.EXAMPLE
    irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex

.EXAMPLE
    & ([scriptblock]::Create((irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1))) -Version 0.1.0-rc.1

.EXAMPLE
    & ([scriptblock]::Create((irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1))) -Jvm -NoModifyPath
#>
[CmdletBinding()]
param(
    [string]$Version = $env:KOMPILE_VERSION,
    [string]$Channel = $(if ($env:KOMPILE_UPDATE_CHANNEL) { $env:KOMPILE_UPDATE_CHANNEL } elseif ($env:KOMPILE_CHANNEL) { $env:KOMPILE_CHANNEL } else { "" }),
    [switch]$Prerelease,
    [switch]$Stable,
    [string]$Variant = $env:KOMPILE_VARIANT,
    [string]$BackendProfile = $env:KOMPILE_BACKEND_PROFILE,
    [string]$Dir = $(if ($env:KOMPILE_INSTALL_DIR) { $env:KOMPILE_INSTALL_DIR } else { Join-Path $env:USERPROFILE ".kompile" }),
    [string]$Url = $env:KOMPILE_BASE_URL,
    [switch]$Native,
    [switch]$Jvm,
    [switch]$NoModifyPath,
    [switch]$Doctor
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"

$GitHubRepo = "GetKompile/kompile"
$StateOwnedRoots = @("config", "data", "models", "components", "fact-sheets", "archives", "anserini")

if ($Prerelease -and $Stable) {
    throw "Cannot combine -Prerelease and -Stable."
}
$ChannelExplicit = $false
if ($Prerelease) {
    if (-not [string]::IsNullOrWhiteSpace($Channel) -and $Channel.Trim().ToLowerInvariant() -ne "prerelease") {
        throw "Cannot combine -Channel $Channel with -Prerelease."
    }
    $ResolvedChannel = "prerelease"
    $ChannelExplicit = $true
}
elseif ($Stable) {
    if (-not [string]::IsNullOrWhiteSpace($Channel) -and $Channel.Trim().ToLowerInvariant() -ne "stable") {
        throw "Cannot combine -Channel $Channel with -Stable."
    }
    $ResolvedChannel = "stable"
    $ChannelExplicit = $true
}
elseif (-not [string]::IsNullOrWhiteSpace($Channel)) {
    $ResolvedChannel = $Channel.Trim().ToLowerInvariant()
    $ChannelExplicit = $true
}
else {
    $ResolvedChannel = "prerelease"
}
if ($ResolvedChannel -ne "prerelease" -and $ResolvedChannel -ne "stable") {
    throw "Unsupported release channel '$ResolvedChannel' (supported: prerelease, stable)."
}

function Write-Step([string]$Message) {
    Write-Host ""
    Write-Host "==> $Message" -ForegroundColor Cyan
}

function Write-Info([string]$Message) {
    Write-Host "  $Message"
}

function Assert-SafeToken([string]$Name, [string]$Value) {
    if ([string]::IsNullOrWhiteSpace($Value) -or ($Value -notmatch '^[A-Za-z0-9][A-Za-z0-9._-]*$')) {
        throw "Invalid ${Name}: $Value"
    }
}

function Get-GitHubHeaders {
    $headers = @{
        "User-Agent" = "kompile-installer"
        "Accept"     = "application/vnd.github+json"
    }
    $token = if ($env:GITHUB_TOKEN) { $env:GITHUB_TOKEN } elseif ($env:GH_TOKEN) { $env:GH_TOKEN } else { "" }
    if (-not [string]::IsNullOrWhiteSpace($token)) {
        $headers["Authorization"] = "Bearer $($token.Trim())"
    }
    return $headers
}

function Test-UrlExists([string]$CandidateUrl) {
    if ($CandidateUrl.StartsWith("file://", [System.StringComparison]::OrdinalIgnoreCase)) {
        $localPath = ([Uri]$CandidateUrl).LocalPath
        return (Test-Path -LiteralPath $localPath -PathType Leaf)
    }
    try {
        $null = Invoke-WebRequest -Uri $CandidateUrl -Method Head -Headers @{ "User-Agent" = "kompile-installer" } -UseBasicParsing -ErrorAction Stop
        return $true
    }
    catch {
        return $false
    }
}

function Resolve-LatestVersion {
    if (-not [string]::IsNullOrWhiteSpace($Version)) {
        $v = $Version.Trim() -replace '^v', ''
        Assert-SafeToken "version" $v
        return $v
    }
    $apiUrl = "https://api.github.com/repos/$GitHubRepo/releases?per_page=100"
    $releases = Invoke-RestMethod -Uri $apiUrl -Headers (Get-GitHubHeaders) -ErrorAction Stop
    foreach ($release in $releases) {
        if ($release.draft) { continue }
        $tag = [string]$release.tag_name
        if ($tag -match '^v?([0-9]+(?:\.[0-9]+)*(?:-[A-Za-z0-9][A-Za-z0-9._-]*)?)$') {
            $ver = $Matches[1]
            $isPre = [bool]$release.prerelease -or $ver.Contains("-")
            if ($ResolvedChannel -eq "stable" -and $isPre) { continue }
            return $ver
        }
    }
    if ($ResolvedChannel -eq "stable") {
        throw "No stable Kompile release was found on GitHub Releases. Pass -Channel prerelease or -Version explicitly."
    }
    throw "Could not determine latest Kompile version from GitHub Releases. Pass -Version explicitly."
}

function Resolve-ReleasePlatform([string]$BasePlatform, [string]$Profile) {
    if ([string]::IsNullOrWhiteSpace($Profile) -or $Profile -eq "cpu") {
        return $BasePlatform
    }
    if ($Profile.StartsWith("cpu-")) {
        return "$BasePlatform-$($Profile.Substring(4))"
    }
    if ($Profile.StartsWith("cuda-")) {
        return "$BasePlatform-$Profile"
    }
    if ($Profile -eq "zluda") {
        return "$BasePlatform-cuda-12.9-zluda"
    }
    if ($Profile.StartsWith("zluda-rocm-")) {
        return "$BasePlatform-cuda-12.9-$Profile"
    }
    return "$BasePlatform-$Profile"
}

function Get-ArchiveUrl([string]$Ver, [string]$Var, [string]$Lane) {
    $name = "kompile-dist-$Ver-$Var-$Lane.zip"
    if (-not [string]::IsNullOrWhiteSpace($Url)) {
        return "$($Url.TrimEnd('/'))/$name"
    }
    return "https://github.com/$GitHubRepo/releases/download/v$Ver/$name"
}

$OverlayVariants = @(
    "local-runtime",
    "contextual-intelligence",
    "coding-tools",
    "kourier",
    "crawl-manager",
    "model-staging",
    "pipeline-serving"
)

function Select-Download([string]$Ver, [string]$Var, [string]$RelPlatform, [string]$Tier) {
    $lanes = @($RelPlatform)
    if (($Var -eq "contextual-intelligence" -or $Var -eq "coding-tools" -or $Var -eq "kourier") -and [string]::IsNullOrWhiteSpace($BackendProfile)) {
        $lanes = @("any", $RelPlatform)
    }
    elseif ($Var -eq "cli-harness" -and [string]::IsNullOrWhiteSpace($BackendProfile)) {
        switch ($Tier) {
            "native" { $lanes = @($RelPlatform) }
            "jvm"    { $lanes = @("any") }
            default  { $lanes = @("any", $RelPlatform) }
        }
    }
    foreach ($lane in $lanes) {
        $candidate = Get-ArchiveUrl $Ver $Var $lane
        if (Test-UrlExists $candidate) {
            return [PSCustomObject]@{
                Variant    = $Var
                Lane       = $lane
                ArchiveUrl = $candidate
                ArchiveName = "kompile-dist-$Ver-$Var-$lane.zip"
            }
        }
    }
    return $null
}

function Test-IsStateOwned([string]$RelPath) {
    $norm = $RelPath.Replace('\', '/').TrimStart('/')
    $first = ($norm -split '/')[0]
    return ($StateOwnedRoots -contains $first)
}

function Assert-SafeZip([string]$ZipPath) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ZipPath)
    try {
        $topDir = $null
        foreach ($entry in $zip.Entries) {
            $name = $entry.FullName.Replace('\', '/').TrimEnd('/')
            if ([string]::IsNullOrEmpty($name)) { continue }
            if ($name.StartsWith("/") -or $name -match '^[A-Za-z]:' -or $name -match '(^|/)\.\.(/|$)') {
                throw "Unsafe archive entry rejected: $name"
            }
            $first = ($name -split '/')[0]
            if ($null -eq $topDir) {
                $topDir = $first
            }
            elseif ($topDir -ne $first) {
                throw "Archive contains multiple top-level directories: $topDir, $first"
            }
        }
        if ($null -eq $topDir) {
            throw "Archive is empty."
        }
        return $topDir
    }
    finally {
        $zip.Dispose()
    }
}

# ── Main ─────────────────────────────────────────────────────────────────────

if (-not [Environment]::Is64BitProcess) {
    throw "Kompile requires 64-bit Windows."
}

$arch = if ($env:PROCESSOR_ARCHITECTURE -eq "ARM64") { "arm64" } else { "x86_64" }
$platform = "windows-$arch"

if (-not [string]::IsNullOrWhiteSpace($Variant)) { Assert-SafeToken "variant" $Variant }
if (-not [string]::IsNullOrWhiteSpace($BackendProfile)) { Assert-SafeToken "backend profile" $BackendProfile }

$harnessTier = $env:KOMPILE_HARNESS_TIER
if ($Native) { $harnessTier = "native" }
elseif ($Jvm) { $harnessTier = "jvm" }

$resolvedVersion = Resolve-LatestVersion
$releasePlatform = Resolve-ReleasePlatform $platform $BackendProfile

$selection = $null
if (-not [string]::IsNullOrWhiteSpace($Variant)) {
    $selection = Select-Download $resolvedVersion $Variant $releasePlatform $harnessTier
    if ($null -eq $selection) {
        throw "No $Variant-$releasePlatform distribution archive was found for version $resolvedVersion."
    }
}
else {
    foreach ($candidateVariant in @("cli-harness", "full", "cli-only")) {
        $selection = Select-Download $resolvedVersion $candidateVariant $releasePlatform $harnessTier
        if ($null -ne $selection) { break }
    }
    if ($null -eq $selection) {
        throw "No compatible Kompile distribution archive was found for $platform in version $resolvedVersion."
    }
}

$resolvedVariant = $selection.Variant
$archiveUrl = $selection.ArchiveUrl
$checksumUrl = "$archiveUrl.sha256"
$archiveName = $selection.ArchiveName
$installDir = [System.IO.Path]::GetFullPath($Dir)

Write-Host ""
Write-Host "Kompile Installer"
Write-Host "=================="
Write-Host ""
Write-Info "Version:   $resolvedVersion"
Write-Info "Variant:   $resolvedVariant"
Write-Info "Platform:  $platform"
Write-Info "Install:   $installDir"
Write-Info "Archive:   $archiveName"
Write-Info "URL:       $archiveUrl"

$tempDir = Join-Path ([System.IO.Path]::GetTempPath()) ("kompile-install-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $tempDir | Out-Null

try {
    $tempArchive = Join-Path $tempDir $archiveName
    $tempChecksum = Join-Path $tempDir "$archiveName.sha256"

    Write-Step "Downloading $archiveName"
    if ($archiveUrl.StartsWith("file://", [System.StringComparison]::OrdinalIgnoreCase)) {
        Copy-Item -LiteralPath ([Uri]$archiveUrl).LocalPath -Destination $tempArchive -Force
    }
    else {
        Invoke-WebRequest -Uri $archiveUrl -OutFile $tempArchive -Headers @{ "User-Agent" = "kompile-installer" } -UseBasicParsing -ErrorAction Stop
    }

    $hasChecksum = $false
    try {
        if ($checksumUrl.StartsWith("file://", [System.StringComparison]::OrdinalIgnoreCase)) {
            $csPath = ([Uri]$checksumUrl).LocalPath
            if (Test-Path -LiteralPath $csPath -PathType Leaf) {
                Copy-Item -LiteralPath $csPath -Destination $tempChecksum -Force
                $hasChecksum = $true
            }
        }
        else {
            Invoke-WebRequest -Uri $checksumUrl -OutFile $tempChecksum -Headers @{ "User-Agent" = "kompile-installer" } -UseBasicParsing -ErrorAction Stop
            $hasChecksum = $true
        }
    }
    catch {
        $hasChecksum = $false
    }

    if ($hasChecksum) {
        Write-Step "Verifying SHA-256 checksum"
        $firstLine = (Get-Content -LiteralPath $tempChecksum -TotalCount 1).Trim()
        $expected = ($firstLine -split '\s+')[0].ToLowerInvariant()
        if ($expected -notmatch '^[0-9a-f]{64}$') {
            throw "Invalid checksum sidecar: $checksumUrl"
        }
        $actual = (Get-FileHash -LiteralPath $tempArchive -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($actual -ne $expected) {
            throw "Checksum mismatch! Expected $expected, got $actual."
        }
        Write-Info "Checksum OK"
    }

    Write-Step "Validating and extracting archive"
    $topDir = Assert-SafeZip $tempArchive
    $extractRoot = Join-Path $tempDir "extract"
    Expand-Archive -LiteralPath $tempArchive -DestinationPath $extractRoot -Force
    $payloadRoot = Join-Path $extractRoot $topDir

    New-Item -ItemType Directory -Force -Path $installDir | Out-Null

    # Clean previously managed non-state files when reinstalling over an existing managed install.
    # Never wipe the base CLI installation when applying a companion overlay.
    $isOverlay = $OverlayVariants -contains $resolvedVariant
    $oldManifest = Join-Path $installDir "manifest.sha256"
    if (-not $isOverlay -and (Test-Path -LiteralPath $oldManifest -PathType Leaf)) {
        foreach ($line in (Get-Content -LiteralPath $oldManifest)) {
            $idx = $line.IndexOf("  ")
            if ($idx -lt 0) { continue }
            $rel = $line.Substring($idx + 2)
            if ([string]::IsNullOrWhiteSpace($rel) -or $rel.Contains("..") -or (Test-IsStateOwned $rel)) { continue }
            $target = Join-Path $installDir $rel
            if (Test-Path -LiteralPath $target -PathType Leaf) {
                Remove-Item -LiteralPath $target -Force -ErrorAction SilentlyContinue
            }
        }
    }

    # Copy payload files into installDir, preserving pre-existing state-owned files.
    # For companion overlays, route .dist-info.json and manifest.sha256 to overlay-scoped files
    # and never overwrite the base CLI's .dist-info.json, manifest.sha256, .version, or .variant.
    Get-ChildItem -LiteralPath $payloadRoot -Recurse -File | ForEach-Object {
        $rel = $_.FullName.Substring($payloadRoot.Length).TrimStart('\', '/')
        $relNorm = $rel.Replace('\', '/')
        if ($isOverlay) {
            if ($relNorm -eq ".dist-info.json") {
                $overlayInfoDest = Join-Path $installDir ".$resolvedVariant-dist-info.json"
                Copy-Item -LiteralPath $_.FullName -Destination $overlayInfoDest -Force
                return
            }
            if ($relNorm -eq "manifest.sha256") {
                $overlayManifestDest = Join-Path $installDir ".$resolvedVariant-manifest.sha256"
                Copy-Item -LiteralPath $_.FullName -Destination $overlayManifestDest -Force
                return
            }
            if ($relNorm -eq ".version" -or $relNorm -eq ".variant") {
                return
            }
        }
        $dest = Join-Path $installDir $rel
        if ((Test-IsStateOwned $rel) -and (Test-Path -LiteralPath $dest)) {
            return
        }
        $parent = Split-Path -Parent $dest
        if (-not (Test-Path -LiteralPath $parent)) {
            New-Item -ItemType Directory -Force -Path $parent | Out-Null
        }
        Copy-Item -LiteralPath $_.FullName -Destination $dest -Force
    }

    if ($isOverlay) {
        $baseDistInfo = Join-Path $installDir ".dist-info.json"
        $overlayDistInfo = Join-Path $installDir ".$resolvedVariant-dist-info.json"
        if ((Test-Path -LiteralPath $baseDistInfo -PathType Leaf) -and (Test-Path -LiteralPath $overlayDistInfo -PathType Leaf)) {
            try {
                $baseObj = Get-Content -LiteralPath $baseDistInfo -Raw | ConvertFrom-Json
                $ovObj = Get-Content -LiteralPath $overlayDistInfo -Raw | ConvertFrom-Json
                if ($resolvedVariant -eq "local-runtime" -and -not [string]::IsNullOrWhiteSpace($ovObj.backendProfile) -and $ovObj.backendProfile -ne "none") {
                    if ($null -eq $baseObj.PSObject.Properties["localRuntimeBackendProfile"]) {
                        $baseObj | Add-Member -NotePropertyName "localRuntimeBackendProfile" -NotePropertyValue $ovObj.backendProfile
                    }
                    else {
                        $baseObj.localRuntimeBackendProfile = $ovObj.backendProfile
                    }
                }
                if ($null -ne $ovObj.components) {
                    if ($null -eq $baseObj.PSObject.Properties["components"] -or $null -eq $baseObj.components) {
                        $baseObj | Add-Member -NotePropertyName "components" -NotePropertyValue ([pscustomobject]@{})
                    }
                    foreach ($prop in $ovObj.components.PSObject.Properties) {
                        if ($null -ne $prop.Value -and $prop.Value.present -eq $true) {
                            if ($null -eq $baseObj.components.PSObject.Properties[$prop.Name]) {
                                $baseObj.components | Add-Member -NotePropertyName $prop.Name -NotePropertyValue $prop.Value
                            }
                            else {
                                $baseObj.components.$($prop.Name) = $prop.Value
                            }
                        }
                    }
                }
                $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
                [System.IO.File]::WriteAllText($baseDistInfo, (($baseObj | ConvertTo-Json -Depth 10) + "`n"), $utf8NoBom)
                $baseManifest = Join-Path $installDir "manifest.sha256"
                if (Test-Path -LiteralPath $baseManifest -PathType Leaf) {
                    $newDigest = (Get-FileHash -Algorithm SHA256 -LiteralPath $baseDistInfo).Hash.ToLowerInvariant()
                    $updatedLines = Get-Content -LiteralPath $baseManifest | ForEach-Object {
                        if ($_ -match '^([0-9a-fA-F]+)\s\s\.dist-info\.json$') {
                            "$newDigest  .dist-info.json"
                        }
                        else {
                            $_
                        }
                    }
                    [System.IO.File]::WriteAllText($baseManifest, (($updatedLines -join "`n") + "`n"), $utf8NoBom)
                }
            }
            catch { }
        }
    }

    # Standard kompile home subdirectories
    foreach ($sub in @(
        "config", "data\input_documents\uploads", "data\shared_files", "data\prompt-templates",
        "data\models\.staging", "data\logs", "data\tool-definitions", "data\folders",
        "data\mcp-servers", "data\mcp-bridges", "data\pids", "anserini\indexes", "components"
    )) {
        New-Item -ItemType Directory -Force -Path (Join-Path $installDir $sub) | Out-Null
    }

    if (-not $isOverlay) {
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        [System.IO.File]::WriteAllText((Join-Path $installDir ".version"), $resolvedVersion, $utf8NoBom)
        if ($ChannelExplicit) {
            $updateConfigDir = Join-Path (Join-Path $env:USERPROFILE ".kompile") "config"
            New-Item -ItemType Directory -Force -Path $updateConfigDir | Out-Null
            $updateConfigPath = Join-Path $updateConfigDir "update.json"
            $updateConfig = [ordered]@{
                channel            = $ResolvedChannel
                checkOnStartup     = $true
                checkIntervalHours = 24
            }
            if (Test-Path -LiteralPath $updateConfigPath -PathType Leaf) {
                try {
                    $existing = Get-Content -LiteralPath $updateConfigPath -Raw | ConvertFrom-Json
                    if ($null -ne $existing.checkOnStartup) { $updateConfig.checkOnStartup = [bool]$existing.checkOnStartup }
                    if ($null -ne $existing.checkIntervalHours) { $updateConfig.checkIntervalHours = [int]$existing.checkIntervalHours }
                }
                catch { }
            }
            [System.IO.File]::WriteAllText($updateConfigPath, (($updateConfig | ConvertTo-Json) + "`n"), $utf8NoBom)
        }
    }

    $binDir = Join-Path $installDir "bin"
    $shouldModifyPath = (-not $NoModifyPath) -and ($env:KOMPILE_MODIFY_PATH -ne "0")
    if ($shouldModifyPath) {
        $userPath = [Environment]::GetEnvironmentVariable("Path", "User")
        $entries = if ([string]::IsNullOrEmpty($userPath)) { @() } else { $userPath -split ';' | Where-Object { $_ -ne "" } }
        $alreadyPresent = $entries | Where-Object { $_.TrimEnd('\') -ieq $binDir.TrimEnd('\') }
        if (-not $alreadyPresent) {
            $newUserPath = if ([string]::IsNullOrEmpty($userPath)) { $binDir } else { "$binDir;$userPath" }
            [Environment]::SetEnvironmentVariable("Path", $newUserPath, "User")
            Write-Info "Added $binDir to user PATH"
        }
        if (($env:Path -split ';') -notcontains $binDir) {
            $env:Path = "$binDir;$env:Path"
        }
        if ($env:GITHUB_ACTIONS -eq "true" -and -not [string]::IsNullOrWhiteSpace($env:GITHUB_PATH)) {
            Add-Content -LiteralPath $env:GITHUB_PATH -Value $binDir
        }
    }

    Write-Step "Installation complete!"
    Write-Host ""
    Write-Info "Installed to: $installDir"
    Write-Info "Binaries:     $binDir"
    Write-Host ""
    switch ($resolvedVariant) {
        "contextual-intelligence" {
            Write-Host "Installed Contextual Intelligence companion overlay (lib\kompile-contextual-intelligence.jar)."
            Write-Host "  kompile-contextual-intelligence   # launch Contextual Intelligence (:8083)"
        }
        "coding-tools" {
            Write-Host "Installed Coding Tools companion overlay (lib\kompile-coding-tools.jar)."
            Write-Host "  kompile-coding-tools              # launch Coding Tools (:8084)"
        }
        "kourier" {
            Write-Host "Installed Kourier companion overlay (lib\kompile-kourier.jar)."
            Write-Host "  kompile-kourier                   # launch Kourier (:8085)"
        }
        "crawl-manager" {
            Write-Host "Installed Crawl Manager companion overlay (lib\kompile-crawl-manager.jar)."
            Write-Host "  kompile-crawl-manager             # launch Crawl Manager (:8082)"
        }
        "model-staging" {
            Write-Host "Installed Model Staging companion overlay (lib\kompile-model-staging.jar)."
            Write-Host "  kompile-model-staging             # launch Model Staging (:8090)"
        }
        "pipeline-serving" {
            Write-Host "Installed Pipeline Serving companion overlay (lib\kompile-pipeline-serving.jar)."
            Write-Host "  kompile-pipeline-serving          # launch Pipeline Serving worker"
        }
        "local-runtime" {
            Write-Host "Installed Local Runtime companion overlay (lib\kompile-local-runtime.jar)."
            Write-Host "  kompile doctor                    # verify local ML/graph runtime"
        }
        default {
            Write-Host "Get started:"
            Write-Host "  kompile chat                  # start an AI chat"
            Write-Host "  kompile web                   # launch the web UI"
            Write-Host "  kompile update --check        # check for updates"
            Write-Host "  kompile doctor                # run environment diagnostics"
            Write-Host "  kompile --help                # see all commands"
        }
    }
    Write-Host ""
    Write-Host "Open a new terminal if 'kompile' is not immediately recognized."
    Write-Host ""

    if ($Doctor) {
        $kompileExe = Join-Path $binDir "kompile.exe"
        $kompileCmd = Join-Path $binDir "kompile.cmd"
        if (Test-Path -LiteralPath $kompileExe) {
            & $kompileExe doctor --no-color
        }
        elseif (Test-Path -LiteralPath $kompileCmd) {
            & $kompileCmd doctor --no-color
        }
    }
}
finally {
    if (Test-Path -LiteralPath $tempDir) {
        Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}
