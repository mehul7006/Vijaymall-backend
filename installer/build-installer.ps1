# Builds installer\output\VijaySuperMall-Setup-<version>.exe from the current backend and app sources.
#   powershell -ExecutionPolicy Bypass -File build-installer.ps1              full build (backend jar + Flutter web + installer)
#   powershell -ExecutionPolicy Bypass -File build-installer.ps1 -SkipBuild   reuse the last jar and web build (same version only)
#   ... -Apk        also the Android app (set VSM_API_BASE to the server address first)
# Needs on THIS (build) PC only: JDK 27 + Maven (IntelliJ's), Flutter, and installer\tools (PostgreSQL files, Inno Setup, WinSW).
param([switch]$SkipBuild, [switch]$Apk, [string]$Version = "")
$ErrorActionPreference = "Stop"
$Here    = $PSScriptRoot
# one number for everything (server, web app, Windows program, Android app, installer): the VERSION file in this folder
if (-not $Version) { $Version = (Get-Content (Join-Path $Here "VERSION") -TotalCount 1).Trim() }
if ($Version -notmatch '^\d{1,3}\.\d{1,2}\.\d{1,2}$') { throw "VERSION must look like 1.2.0 (found '$Version')" }
$v = $Version.Split("."); $BuildNumber = [int]$v[0] * 10000 + [int]$v[1] * 100 + [int]$v[2]   # Android wants a whole number that only grows
$link = (Get-Item $Here).Target; if ($link) { $Here = @($link)[0] }   # started through the link E:\vijay mall\installer
$Backend = Join-Path $Here ".." | Resolve-Path
$AppSrc  = "E:\Vijay mall Qoder\vijay_super_mall"
$Jdk     = Join-Path $env:USERPROFILE ".jdks\openjdk-27.0.1.0.3"
$Maven   = "C:\Program Files\JetBrains\IntelliJ IDEA 2026.2.3\plugins\maven-plugin\lib\maven3\bin\mvn.cmd"
$Flutter = "E:\flutter\bin\flutter.bat"
$Tools   = Join-Path $Here "tools"
$Stage   = Join-Path $Here "build\stage"
$Iscc    = Join-Path $Tools "innosetup\ISCC.exe"

function Step($m) { Write-Host ""; Write-Host "==> $m" -ForegroundColor Cyan }
function Check($code, $what) { if ($code -ne 0) { throw "$what failed (exit $code)" } }

if (-not $SkipBuild) {
  Step "Backend jar (Maven, tests skipped)"
  $env:JAVA_HOME = $Jdk
  Push-Location $Backend; & $Maven -q clean package -DskipTests "-Dapp.version=$Version"; $c = $LASTEXITCODE; Pop-Location; Check $c "Maven build"
  Step "Flutter web app (API on the same address it is opened from)"
  Push-Location $AppSrc; & $Flutter build web --release --no-wasm-dry-run --build-name=$Version --build-number=$BuildNumber --dart-define=API_BASE=origin "--dart-define=APP_VERSION=$Version"; $c = $LASTEXITCODE; Pop-Location; Check $c "Flutter build"
}

Step "Java runtime (jlink)"
$runtime = Join-Path $Here "build\runtime"
if (-not (Test-Path (Join-Path $runtime "bin\java.exe"))) {
  & (Join-Path $Jdk "bin\jlink.exe") --add-modules "java.se,jdk.unsupported,jdk.zipfs,jdk.management,jdk.charsets,jdk.localedata,jdk.naming.dns,jdk.crypto.cryptoki,jdk.jfr,jdk.net,jdk.security.auth,jdk.httpserver" `
    --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output $runtime
  Check $LASTEXITCODE "jlink"
}

Step "PostgreSQL server files"
$pg = Join-Path $Here "build\pgsql"
if (-not (Test-Path (Join-Path $pg "bin\postgres.exe"))) {
  $full = Join-Path $Tools "pgsql-full\pgsql"
  if (-not (Test-Path $full)) { Expand-Archive (Join-Path $Tools "dl\pgsql.zip") (Join-Path $Tools "pgsql-full") }
  New-Item -ItemType Directory -Force $pg | Out-Null
  foreach ($d in "bin", "lib", "share") { Copy-Item -Recurse (Join-Path $full $d) $pg }
  Copy-Item (Join-Path $full "server_license.txt") $pg
  Get-ChildItem $pg -Recurse -Filter *.pdb | Remove-Item
  Remove-Item -Recurse -Force (Join-Path $pg "share\doc") -ErrorAction SilentlyContinue
  Get-ChildItem (Join-Path $pg "bin") -Include stackbuilder.exe, "wx*.dll", libcurl.lib, test_cloexec.exe, testplug.dll -Recurse | Remove-Item
  # the Visual C++ runtime PostgreSQL is built with (a fresh Windows may not have it)
  foreach ($f in "vcruntime140.dll", "vcruntime140_1.dll", "msvcp140.dll") { Copy-Item (Join-Path $env:SystemRoot "System32\$f") (Join-Path $pg "bin") }
}

Step "Desktop program (VijaySuperMall.exe)"
& (Join-Path $Here "desktop\build-desktop.ps1") -Version $Version | Out-Null

Step "Staging"
# a local test server may be running from build\stage (local-test\start-local.bat): leave its files alone and stage next to it
$StageName = "build\stage"
$StageFull = [IO.Path]::GetFullPath($Stage); $StageLink = "E:\vijay mall\installer\build\stage"
if (Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -and ($_.CommandLine.Replace("/", "\") -match ([regex]::Escape($StageFull) + "\\|" + [regex]::Escape($StageLink) + "\\")) -and $_.Name -match "^(java|postgres)" }) {
  $StageName = "build\stage-setup"; $Stage = Join-Path $Here $StageName
  Write-Host "build\stage is in use by a local test server: using $StageName"
}
if (Test-Path $Stage) { Remove-Item -Recurse -Force $Stage }
New-Item -ItemType Directory -Force (Join-Path $Stage "app"), (Join-Path $Stage "service"), (Join-Path $Stage "scripts") | Out-Null
Copy-Item -Recurse $runtime (Join-Path $Stage "runtime")
Copy-Item -Recurse $pg (Join-Path $Stage "pgsql")
$jar = Join-Path $Backend "target\mall-api-0.1.0-SNAPSHOT.jar"
if (-not (Test-Path $jar)) { throw "No backend jar at $jar" }
Copy-Item $jar (Join-Path $Stage "app\mall-api.jar")
$web = Join-Path $AppSrc "build\web"
if (-not (Test-Path (Join-Path $web "index.html"))) { throw "No web build at $web" }
Copy-Item -Recurse $web (Join-Path $Stage "web")
Copy-Item (Join-Path $Tools "dl\WinSW-x64.exe") (Join-Path $Stage "service\VijayMallServer.exe")
Copy-Item (Join-Path $Here "scripts\*.ps1") (Join-Path $Stage "scripts")
Copy-Item (Join-Path $Here "assets\app.ico") (Join-Path $Stage "app.ico")
New-Item -ItemType Directory -Force (Join-Path $Stage "desktop") | Out-Null
Copy-Item (Join-Path $Here "desktop\bin\*") (Join-Path $Stage "desktop")

Step "Installer (Inno Setup)"
& $Iscc "/DAppVersion=$Version" "/DStage=$StageName" (Join-Path $Here "VijaySuperMall.iss")
Check $LASTEXITCODE "Inno Setup"
$exe = Get-ChildItem (Join-Path $Here "output") -Filter *.exe | Sort-Object LastWriteTime | Select-Object -Last 1

# update.json = what the app's "Update now" checks before it installs anything: version, size and SHA-256, signed with your private key
$PrivateKey = Join-Path $env:USERPROFILE ".vijay-mall\update-private-key.pem"
if (Test-Path $PrivateKey) {
  Step "Signing the release"
  & (Join-Path $Jdk "bin\java.exe") (Join-Path $Here "signing\SignRelease.java") sign $PrivateKey $exe.FullName $Version (Join-Path $Here "RELEASE_NOTES.txt") (Join-Path $Here "output\update.json")
  Check $LASTEXITCODE "Signing"
} else { Write-Warning "No private key at ${PrivateKey}: this installer can be run by hand, but not offered as an automatic update." }

if ($Apk) {
  Step "Android app"
  if (-not $env:VSM_API_BASE) { throw "Set VSM_API_BASE to the server address the phones use (for example https://shop.example.in) before -Apk" }
  # the Android tools do not run on the Java 27 the server is built with
  $androidJdk = if ($env:ANDROID_JDK) { $env:ANDROID_JDK } else { "E:\Android\jdk-17.0.2" }
  if (-not (Test-Path (Join-Path $androidJdk "bin\java.exe"))) { throw "Set ANDROID_JDK to a Java 17 folder before -Apk" }
  $env:JAVA_HOME = $androidJdk
  Push-Location $AppSrc
  & $Flutter build apk --release --build-name=$Version --build-number=$BuildNumber "--dart-define=API_BASE=$env:VSM_API_BASE" "--dart-define=APP_VERSION=$Version"; $c = $LASTEXITCODE
  Pop-Location; Check $c "Android build"
  Copy-Item (Join-Path $AppSrc "build\app\outputs\flutter-apk\app-release.apk") (Join-Path $Here "output\VijaySuperMall-$Version.apk") -Force
}
Write-Host ("Done: {0} ({1} MB)" -f $exe.FullName, [math]::Round($exe.Length / 1MB))
