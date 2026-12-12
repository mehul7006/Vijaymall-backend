# Vijay Super Mall - installs the update the server has downloaded and checked. Runs as the scheduled task "Vijay Super Mall update" (as SYSTEM,
# started only by the server when an admin pressed "Update now"), because the installer stops the server and everything the server started.
# How it ended is written to updates\result.json, which the admin's update page shows.
$ErrorActionPreference = "Stop"
$Data    = Join-Path $env:ProgramData "VijaySuperMall"
$Updates = Join-Path $Data "updates"
$Setup   = Join-Path $Updates "VijaySuperMall-Setup.exe"
$Log     = Join-Path $Data "logs\update.log"
$App     = Split-Path -Parent $PSScriptRoot
$Health  = "http://127.0.0.1:8766/actuator/health"
$VersionUrl = "http://127.0.0.1:8765/api/v1/public/version"

function Log($m) { Add-Content -Path $Log -Value ("{0}  {1}" -f (Get-Date -Format "yyyy-MM-dd HH:mm:ss"), $m) -Encoding UTF8 }
function Result([bool]$ok, $message) {
  Log $message
  $json = @{ ok = $ok; message = $message; at = (Get-Date).ToUniversalTime().ToString("s") + "Z" } | ConvertTo-Json -Compress
  [IO.File]::WriteAllText((Join-Path $Updates "result.json"), $json)      # UTF-8 without a byte order mark, as Java expects it
}
function Server-Version { try { return (Invoke-RestMethod -TimeoutSec 5 $VersionUrl).version } catch { return $null } }

try {
  $old = Server-Version
  Log "==== Update started (running version: $old) ===="
  $p = Start-Process -FilePath $Setup -Wait -PassThru -ArgumentList "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/SP-", "/LOG=`"$(Join-Path $Data 'logs\update-setup.log')`""
  Log "Installer ended with code $($p.ExitCode)"

  # an installer that stopped half way: put the desktop program back and start the services again
  $exe = Join-Path $App "VijaySuperMall.exe"
  if (-not (Test-Path $exe)) {
    foreach ($f in Get-ChildItem $App -Filter "*.old" -ErrorAction SilentlyContinue) {
      $name = $f.FullName -replace '\.\d+\.old$', ''
      if (-not (Test-Path $name)) { Copy-Item $f.FullName $name }
    }
  }
  foreach ($s in "VijayMallDB", "VijayMallServer") {
    $svc = Get-Service -Name $s -ErrorAction SilentlyContinue
    if ($svc -and $svc.Status -ne "Running") { Log "Starting $s"; Start-Service -Name $s -ErrorAction SilentlyContinue }
  }
  $up = $false
  for ($i = 0; $i -lt 90 -and -not $up; $i++) {
    try { $up = (Invoke-WebRequest -UseBasicParsing -TimeoutSec 5 $Health).StatusCode -eq 200 } catch { Start-Sleep -Seconds 4 }
  }
  $new = Server-Version
  if ($p.ExitCode -eq 0 -and $up -and $new -and $new -ne $old) { Result $true "Updated from $old to $new." }
  elseif ($up) { Result $false "The update did not finish; version $new is running. Details: $Data\logs\setup.log and update-setup.log" }
  else { Result $false "The server did not start after the update. Details: $Data\logs\setup.log and mall.log" }
} catch {
  Result $false ("The update stopped: " + $_.Exception.Message)
}
