# Copyright 2026 Kompile Inc.
# Licensed under the Apache License, Version 2.0.
#
# Stages (or clears) optional bundled Kompile harness sidecar binaries/JARs on Windows.
# Usage:
#   .\kompile-desktop\scripts\stage-harness.ps1 -Mode thin [-Target all|tauri|electron]
#   .\kompile-desktop\scripts\stage-harness.ps1 -Mode bundled [-From C:\path\to\kompile] [-Target all|tauri|electron]

param(
    [ValidateSet("thin", "bundled")]
    [string]$Mode = "thin",
    [ValidateSet("all", "tauri", "electron")]
    [string]$Target = "all",
    [string]$From = $(if ($env:KOMPILE_HOME) { $env:KOMPILE_HOME } else { Join-Path $env:USERPROFILE ".kompile" })
)

$ErrorActionPreference = "Stop"
$DesktopRoot = Resolve-Path (Join-Path $PSScriptRoot "..")

$Targets = @()
if ($Target -eq "all" -or $Target -eq "tauri") {
    $Targets += Join-Path $DesktopRoot "tauri\src-tauri\resources\harness"
}
if ($Target -eq "all" -or $Target -eq "electron") {
    $Targets += Join-Path $DesktopRoot "electron\resources\harness"
}

foreach ($Dest in $Targets) {
    New-Item -ItemType Directory -Force -Path $Dest | Out-Null
    Get-ChildItem -Path $Dest -Force | Where-Object { $_.Name -ne ".gitkeep" } | Remove-Item -Recurse -Force

    if ($Mode -eq "thin") {
        Write-Host "[stage-harness] thin mode: cleared $Dest"
        continue
    }

    $Copied = 0
    $BinCandidates = @(
        "bin\kompile-chat.exe",
        "bin\kompile-chat-harness.exe",
        "bin\kompile.exe",
        "bin\kompile.cmd",
        "kompile-chat.exe",
        "kompile-chat-harness.exe",
        "kompile.exe"
    )
    foreach ($Rel in $BinCandidates) {
        $Src = Join-Path $From $Rel
        if (Test-Path -Path $Src -PathType Leaf) {
            Copy-Item -Path $Src -Destination (Join-Path $Dest (Split-Path $Rel -Leaf)) -Force
            $Copied++
        }
    }

    $JarCandidates = @(
        "lib\kompile-chat-harness.jar",
        "lib\kompile-cli.jar",
        "kompile-chat-harness.jar",
        "kompile-cli.jar"
    )
    foreach ($Rel in $JarCandidates) {
        $Src = Join-Path $From $Rel
        if (Test-Path -Path $Src -PathType Leaf) {
            $LibDest = Join-Path $Dest "lib"
            New-Item -ItemType Directory -Force -Path $LibDest | Out-Null
            Copy-Item -Path $Src -Destination (Join-Path $LibDest (Split-Path $Rel -Leaf)) -Force
            $Copied++
        }
    }

    $JreSrc = Join-Path $From "jre"
    if (Test-Path -Path $JreSrc -PathType Container) {
        Copy-Item -Path $JreSrc -Destination (Join-Path $Dest "jre") -Recurse -Force
        $Copied++
    }

    if ($Copied -eq 0) {
        throw "[stage-harness] Bundled mode requested, but no harness binaries or JARs were found in $From"
    }
    Write-Host "[stage-harness] bundled mode: staged $Copied artifact(s) from $From into $Dest"
}
