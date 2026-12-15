# Step-by-Step Manual Install (No Pipe-to-Shell Script)

Prefer not to pipe a remote shell script into `bash` or `iex`? You can install Kompile completely by hand in a few minutes using only the signed-checksum archives published on [GitHub Releases](https://github.com/GetKompile/kompile/releases).

Everything lives inside a single folder on your machine (`~/.kompile` on macOS/Linux, `%USERPROFILE%\.kompile` on Windows), with no system-wide root privileges required and no hidden modifications outside that directory.

---

## Step 1: Download the release archive and its `.sha256` checksum

Open [GitHub Releases](https://github.com/GetKompile/kompile/releases), pick the latest release you want, and download **both** the archive and its matching `.sha256` checksum file from the **Assets** list:

| Option | Works On | Asset to Download |
|---|---|---|
| **Default (portable CLI & Web Harness)** | macOS, Linux, Windows (any architecture) | `kompile-dist-<version>-cli-harness-any.zip` + `.sha256` |
| **Standalone native binary (optional)** | macOS Apple Silicon | `kompile-dist-<version>-cli-harness-macosx-arm64.tar.gz` + `.sha256` |
| **Standalone native binary (optional)** | Linux x86_64 | `kompile-dist-<version>-cli-harness-linux-x86_64.tar.gz` + `.sha256` |
| **Standalone native binary (optional)** | Linux ARM64 | `kompile-dist-<version>-cli-harness-linux-arm64.tar.gz` + `.sha256` |
| **Standalone native binary (optional)** | Windows x86_64 | `kompile-dist-<version>-cli-harness-windows-x86_64.zip` + `.sha256` |

*(You can download both files directly in your browser — no terminal download command is required.)*

---

## Step 2: Verify the SHA-256 checksum

Before extracting anything, verify that the downloaded archive matches the published `.sha256` file.

### macOS

```bash
cd ~/Downloads
shasum -a 256 -c kompile-dist-*.sha256
```

### Linux

```bash
cd ~/Downloads
sha256sum -c kompile-dist-*.sha256
```

Look for `OK` before continuing.

### Windows (PowerShell)

```powershell
cd $HOME\Downloads
$archive = (Get-Item .\kompile-dist-*.zip | Select-Object -First 1).Name
$expected = ((Get-Content "$archive.sha256" -Raw).Trim() -split '\s+')[0].ToLowerInvariant()
$actual = (Get-FileHash ".\$archive" -Algorithm SHA256).Hash.ToLowerInvariant()
if ($actual -eq $expected) { "OK: $actual" } else { throw "Checksum mismatch! Expected $expected, got $actual" }
```

---

## Step 3: Inspect (optional) and extract into `~/.kompile`

Every Kompile release archive contains a single top-level directory (`kompile-dist-<version>-.../`) holding `bin/`, `lib/`, and an internal `manifest.sha256`.

### macOS & Linux (`.zip` — default portable archive)

```bash
# Optional: inspect every file inside the archive before extracting
unzip -l ~/Downloads/kompile-dist-*-cli-harness-any.zip

# Extract to a temporary staging folder and copy the inner contents into ~/.kompile
mkdir -p ~/.kompile /tmp/kompile-stage
unzip -q ~/Downloads/kompile-dist-*-cli-harness-any.zip -d /tmp/kompile-stage
cp -R /tmp/kompile-stage/*/. ~/.kompile/
rm -rf /tmp/kompile-stage

# Ensure the launcher is executable
chmod +x ~/.kompile/bin/kompile
```

### macOS & Linux (`.tar.gz` — native binary archive)

```bash
# Optional: inspect every file inside the archive before extracting
tar -tzf ~/Downloads/kompile-dist-*-cli-harness-*.tar.gz

# Strip the single top-level folder and extract directly into ~/.kompile
mkdir -p ~/.kompile
tar -xzf ~/Downloads/kompile-dist-*-cli-harness-*.tar.gz -C ~/.kompile --strip-components=1
chmod +x ~/.kompile/bin/kompile
```

### Windows (PowerShell)

```powershell
$installDir = Join-Path $HOME ".kompile"
$stageDir = Join-Path $env:TEMP "kompile-stage"
Remove-Item -Recurse -Force $stageDir -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $installDir, $stageDir | Out-Null

$archive = (Get-Item "$HOME\Downloads\kompile-dist-*.zip" | Select-Object -First 1).FullName
Expand-Archive -LiteralPath $archive -DestinationPath $stageDir -Force

$innerRoot = (Get-ChildItem -Directory $stageDir | Select-Object -First 1).FullName
Copy-Item -Path (Join-Path $innerRoot "*") -Destination $installDir -Recurse -Force
Remove-Item -Recurse -Force $stageDir
```

> [!TIP]
> **Optional internal manifest check (macOS / Linux):** Every extracted distribution includes `~/.kompile/manifest.sha256` covering every managed file. Verify it anytime with `(cd ~/.kompile && shasum -a 256 -c manifest.sha256)` on macOS or `(cd ~/.kompile && sha256sum -c manifest.sha256)` on Linux.

---

## Step 4: Add `bin/` to your `PATH` (or run directly)

You can skip modifying your shell profile entirely and run `~/.kompile/bin/kompile` directly. If you want `kompile` available in every new terminal:

### macOS (zsh)

```bash
echo 'export PATH="$HOME/.kompile/bin:$PATH"' >> ~/.zshrc
source ~/.zshrc
```

### Linux (bash)

```bash
echo 'export PATH="$HOME/.kompile/bin:$PATH"' >> ~/.bashrc
source ~/.bashrc
```

### Windows (PowerShell — current user only, no admin required)

```powershell
$binDir = Join-Path $HOME ".kompile\bin"
$userPath = [Environment]::GetEnvironmentVariable("Path", "User")
if (-not ($userPath -split ";" | Where-Object { $_ -eq $binDir })) {
  [Environment]::SetEnvironmentVariable("Path", "$binDir;$userPath", "User")
}
$env:Path = "$binDir;$env:Path"
```

---

## Step 5: Verify the installation and launch

```bash
kompile --version
kompile doctor
```

Once `kompile doctor` passes, start your first session:

```bash
kompile onboard          # Interactive wizard: sign in to a provider, import chats, configure defaults
kompile chat             # Terminal coding harness in the current folder
kompile chat --web       # Multi-project Web Harness UI in your browser (:8081)
```

---

## Alternative: Audit the install script locally before running it

If you prefer the automated installer's conveniences (automatic platform detection, release channel selection, and safe upgrades) without piping directly from the web, download the script to a file, read it yourself, and run it locally:

### macOS & Linux

```bash
curl -fsSLO https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh
less install.sh                                  # Inspect the entire script first
bash ./install.sh --no-modify-path               # Run locally (omit --no-modify-path to update PATH)
```

### Windows (PowerShell)

```powershell
Invoke-WebRequest https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 -OutFile .\install.ps1
notepad .\install.ps1                            # Inspect the entire script first
.\install.ps1 -NoModifyPath                      # Run locally (omit -NoModifyPath to update PATH)
```

---

## Updating or adding companion apps later

- **Check for updates without changing files:** `kompile update --check`
- **Apply a verified self-update:** `kompile update` (checks both the external `.sha256` sidecar and internal `manifest.sha256`), or repeat Steps 1–3 with a newer release archive.
- **Add optional companions** (such as `coding-tools`, `contextual-intelligence`, `crawl-manager`, `local-runtime`, `model-staging`, or `pipeline-serving`): run `kompile install <component>` or download the companion archive manually from [GitHub Releases](https://github.com/GetKompile/kompile/releases) — see **[Modular Companion Apps](./companion-modules.md)** and **[Installation & Updates](./installation.md)**.
