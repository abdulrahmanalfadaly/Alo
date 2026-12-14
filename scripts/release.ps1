# Builds, signs and publishes a release from this PC (much faster than GitHub's builders).
#   .\scripts\release.ps1
# Builds the current commit (commit your changes first), runs the unit tests, pushes the commit,
# and publishes "Version X" on GitHub, where the app on the phone finds it.
# Needs: the GitHub CLI logged in, and the signing key (keystore.properties + keystore\release.jks)
# either in the project folder or in -KeyDir.
param(
    [string]$Repo = "abdulrahmanalfadaly/jum3a-translator",
    [string]$KeyDir = "$env:USERPROFILE\Jum3a-signing-key",
    # The release notes are this commit's message (the latest commit by default).
    [string]$NotesCommit = "HEAD"
)
# Not "Stop": in Windows PowerShell 5.1 that turns any stderr line from git/gh/gradle into a crash.
$ErrorActionPreference = "Continue"
Set-Location (Split-Path $PSScriptRoot -Parent)
$started = Get-Date

function Fail($msg) { Write-Host $msg -ForegroundColor Red; exit 1 }

# 1. Build exactly what is committed.
if (git status --porcelain --untracked-files=no) { Fail "Commit your changes first." }
$sha = (git rev-parse HEAD).Trim()

# 2. Signing key. Its values go to Gradle through environment variables and are never printed.
$propsFile = if (Test-Path keystore.properties) { (Resolve-Path keystore.properties).Path } else { Join-Path $KeyDir "keystore.properties" }
if (-not (Test-Path $propsFile)) { Fail "Signing key not found ($propsFile)." }
$props = @{}
Get-Content $propsFile | ForEach-Object {
    if ($_ -match '^\s*([^#=]+?)\s*=\s*(.*?)\s*$') { $props[$Matches[1]] = $Matches[2] }
}
$store = Join-Path (Split-Path $propsFile -Parent) $props['storeFile']
if (-not (Test-Path $store)) { Fail "Keystore file not found: $store" }

# 3. Build number (hidden, orders releases) and version (what people see).
$json = gh release list --repo $Repo --limit 200 --json tagName,name
if ($LASTEXITCODE -ne 0) { Fail "Couldn't read the releases from GitHub. Run 'gh auth status'." }
# Windows PowerShell 5.1 returns a JSON array as one object: unroll it into its items.
$parsed = ($json -join "`n") | ConvertFrom-Json
$releases = @($parsed | ForEach-Object { $_ })
$numbers = @($releases | ForEach-Object { $m = [regex]::Match([string]$_.tagName, '(\d+)$'); if ($m.Success) { [int]$m.Value } })
if ($releases.Count -gt 0 -and $numbers.Count -eq 0) { Fail "Couldn't read the build numbers of the existing releases." }
$build = 1 + [int](($numbers | Measure-Object -Maximum).Maximum)
$base = ((Get-Content gradle.properties | Where-Object { $_ -match '^appVersion=' }) -replace '^appVersion=', '').Trim()
if (-not $base) { $base = "1.0" }
$names = @($releases | ForEach-Object { [string]$_.name })
$version = $base
$n = 0
while ($names -contains "Version $version") { $n++; $version = "$base.$n" }
Write-Host "Building Version $version (build $build)..." -ForegroundColor Cyan

# 4. Tests, then the signed release APK.
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr" }
$env:BUILD_NUMBER = "$build"
$env:APP_VERSION = $version
$env:SIGNING_STORE_FILE = $store
$env:SIGNING_STORE_PASSWORD = $props['storePassword']
$env:SIGNING_KEY_ALIAS = $props['keyAlias']
$env:SIGNING_KEY_PASSWORD = $props['keyPassword']
$env:CI = "true" # makes the build refuse to fall back to a debug key, which phones couldn't update from
$t = Get-Date
& .\gradlew.bat testDebugUnitTest assembleRelease --console=plain -q
$ok = $LASTEXITCODE -eq 0
foreach ($v in 'SIGNING_STORE_FILE', 'SIGNING_STORE_PASSWORD', 'SIGNING_KEY_ALIAS', 'SIGNING_KEY_PASSWORD', 'CI') {
    Remove-Item "Env:$v" -ErrorAction SilentlyContinue
}
if (-not $ok) { Fail "Build or tests failed. Nothing was published." }
Write-Host "Built and tested in $([int]((Get-Date) - $t).TotalSeconds)s." -ForegroundColor Cyan

$apk = @(
    (Join-Path $env:USERPROFILE ".gradle-builds\Jum3aTranslate\app\outputs\apk\release\app-release.apk"),
    "app\build\outputs\apk\release\app-release.apk"
) | Where-Object { (Test-Path $_) -and (Get-Item $_).LastWriteTime -ge $started } | Select-Object -First 1
if (-not $apk) { Fail "The new APK wasn't found." }

# 5. Push the commit, then publish. The tag must end in the build number: installed apps read it.
git push -q origin main
if ($LASTEXITCODE -ne 0) { Fail "git push failed. Nothing was published." }
$tmp = Join-Path $env:TEMP "jum3a-release"
New-Item -ItemType Directory -Force $tmp | Out-Null
$asset = Join-Path $tmp "Jum3aTranslate-$version.apk"
Copy-Item $apk $asset -Force
$notes = Join-Path $tmp "notes.txt"
[IO.File]::WriteAllText($notes, ((git log -1 --pretty=%B $NotesCommit) -join "`n"), (New-Object Text.UTF8Encoding $false))
$t = Get-Date
gh release create "v$version-build$build" $asset --repo $Repo --title "Version $version" --notes-file $notes --target $sha
if ($LASTEXITCODE -ne 0) { Fail "Publishing the release failed." }
Write-Host "Uploaded in $([int]((Get-Date) - $t).TotalSeconds)s." -ForegroundColor Cyan

# 6. Keep only the 15 newest releases.
$parsed = ((gh release list --repo $Repo --limit 200 --json tagName,createdAt) -join "`n") | ConvertFrom-Json
$all = @($parsed | ForEach-Object { $_ } | Sort-Object createdAt -Descending)
$all | Select-Object -Skip 15 | ForEach-Object { gh release delete $_.tagName --repo $Repo --cleanup-tag --yes | Out-Null }

$took = [int]((Get-Date) - $started).TotalSeconds
Write-Host "Published Version $version in ${took}s. The phone will offer the update." -ForegroundColor Green
