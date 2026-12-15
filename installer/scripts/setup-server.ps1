# Vijay Super Mall - main PC (server) set-up. Run by the installer as Administrator; safe to run again (upgrade / repair).
#   1. data folders under C:\ProgramData\VijaySuperMall (database, pictures, files, logs, backups, settings)
#   2. settings with fresh random secrets (first install only; an upgrade keeps them)
#   3. PostgreSQL: creates the database the first time, runs it as the Windows service VijayMallDB (port 55432, this PC only)
#   4. the backend + web app as the Windows service VijayMallServer (port 8765, reachable from the shop's other PCs)
#   5. firewall rule for port 8765, a daily database backup, then waits until the server answers
# Exit code 0 = all running. Anything else = see C:\ProgramData\VijaySuperMall\logs\setup.log
param(
  [string]$AdminEmail = "admin@vijaysupermall.local",
  [string]$OtpFixedCode = "12345",
  [string]$MasterPasswordFile = ""                                  # private temporary file from the installer; deleted here. Empty = keep the old one
)
$ErrorActionPreference = "Stop"
$App      = Split-Path -Parent $PSScriptRoot                       # C:\Program Files\VijaySuperMall
$Data     = Join-Path $env:ProgramData "VijaySuperMall"
$Config   = Join-Path $Data "config"
$PgData   = Join-Path $Data "pgdata"
$Logs     = Join-Path $Data "logs"
$Backups  = Join-Path $Data "backups"
$Updates  = Join-Path $Data "updates"
$UpdateTask = "Vijay Super Mall update"
$Pg       = Join-Path $App "pgsql\bin"
$DbPort   = 55432
$WebPort  = 8765
$MgmtPort = 8766
$DbSvc    = "VijayMallDB"
$AppSvc   = "VijayMallServer"
$Props    = Join-Path $Config "application.properties"
$SuperPw  = Join-Path $Config "db-superuser.txt"

New-Item -ItemType Directory -Force -Path $Data, $Config, $Logs, $Backups, $Updates, (Join-Path $Data "images"), (Join-Path $Data "files") | Out-Null
$LogFile = Join-Path $Logs "setup.log"
function Log($m) { $line = "{0}  {1}" -f (Get-Date -Format "yyyy-MM-dd HH:mm:ss"), $m; Add-Content -Path $LogFile -Value $line -Encoding UTF8; Write-Host $line }
function Fail($m) { Log "ERROR: $m"; exit 1 }
function Fwd($p) { $p -replace '\\', '/' }                          # Java / properties files want forward slashes
function Secret([int]$bytes, [switch]$Hex) {
  $b = New-Object byte[] $bytes
  [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b)
  if ($Hex) { return -join ($b | ForEach-Object { $_.ToString("x2") }) }
  return [Convert]::ToBase64String($b)
}
function Read-Prop($name) {
  foreach ($l in Get-Content $Props) { if ($l -match "^\s*$([regex]::Escape($name))\s*=(.*)$") { return $Matches[1].Trim() } }
  return $null
}
# Runs a program, logs its output, returns its exit code (native tools write progress to stderr: never treat that as a failure)
function Run($exe, [string[]]$argList) {
  $old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
  $out = & $exe @argList 2>&1 | Out-String
  $code = $LASTEXITCODE
  $ErrorActionPreference = $old
  if ($out.Trim()) { Log ("  " + ($out.Trim() -replace "`r?`n", "`r`n  ")) }
  return $code
}
function Wait-Port($port, $seconds) {
  for ($i = 0; $i -lt $seconds; $i++) {
    $c = New-Object Net.Sockets.TcpClient
    try { $c.Connect("127.0.0.1", $port); $c.Close(); return $true } catch { Start-Sleep -Seconds 1 } finally { $c.Dispose() }
  }
  return $false
}
# Keeps ordinary users out of a folder (the settings hold the secrets). Only the folder's own permissions are set: the files and
# folders inside inherit them, so Administrators and SYSTEM can always read everything back.
#   1. repair: Administrators own it all again and every item inside goes back to plain inherited permissions
#      (an earlier installer version left the settings unreadable even for Administrators)
#   2. the folder keeps Windows' normal permissions minus Users / Authenticated Users / Everyone, plus full control for
#      Administrators, SYSTEM and (where given) the database's service account
# SIDs, not names, so it works in every Windows language.
function Lock-Folder($path, [string]$extra) {
  $null = Run "icacls.exe" @($path, "/setowner", "*S-1-5-32-544", "/T", "/C", "/Q")
  $null = Run "icacls.exe" @($path, "/reset", "/T", "/C", "/Q")
  $null = Run "icacls.exe" @($path, "/inheritance:d", "/C", "/Q")
  $null = Run "icacls.exe" @($path, "/remove:g", "*S-1-5-32-545", "*S-1-5-11", "*S-1-1-0", "/C", "/Q")
  $grants = @("*S-1-5-32-544:(OI)(CI)F", "*S-1-5-18:(OI)(CI)F")
  if ($extra) { $grants += $extra }
  $null = Run "icacls.exe" (@($path, "/grant") + $grants + @("/C", "/Q"))
}

# Any error nobody expected: write it (with the line) to setup.log, so the installer's message always has a reason to point to
trap {
  Log ("ERROR (unexpected): " + $_.Exception.Message + "  [setup-server.ps1 line " + $_.InvocationInfo.ScriptLineNumber + ": " + ($_.InvocationInfo.Line).Trim() + "]")
  exit 1
}

Log "==== Vijay Super Mall server set-up (install folder: $App) ===="

# ---- 0. stop what an earlier install left running, so its files can be replaced and nothing holds the ports ----
foreach ($s in $AppSvc, $DbSvc) {
  $svc = Get-Service -Name $s -ErrorAction SilentlyContinue
  if ($svc -and $svc.Status -ne "Stopped") { Log "Stopping $s ..."; Stop-Service -Name $s -Force -ErrorAction SilentlyContinue }
}

# ---- 1. the backend's port must be free (8765 for the app, 8766 for the private health check) ----
foreach ($port in $WebPort, $MgmtPort) {
  $busy = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
  if ($busy) {
    $p = Get-Process -Id ($busy | Select-Object -First 1).OwningProcess -ErrorAction SilentlyContinue
    Fail "Port $port is already used by '$($p.ProcessName)' (process $($p.Id)). Close that program and run the installer again."
  }
}

if (Test-Path $Config) { Lock-Folder $Config }

# ---- 2. settings (secrets are made once; an upgrade keeps them, or every user would be signed out and saved payment keys lost) ----
if (-not (Test-Path $Props)) {
  Log "Writing new settings with fresh random secrets: $Props"
  $dbPw = Secret 24 -Hex
  @(
    "# Vijay Super Mall settings, made by the installer on $(Get-Date -Format s). Keep private: it holds the secrets.",
    "# Change a value, then restart the service 'Vijay Super Mall - server' (services.msc) to apply it.",
    "",
    "# dev = TEST mode: fixed login code, sample data on an empty database. For real use switch to prod and set the SMTP_* lines.",
    "spring.profiles.active=dev",
    "APP_ENV=shop",
    "OTP_CHANNEL=console",
    "SMS_CHANNEL=console",
    "OTP_FIXED_CODE=$OtpFixedCode",
    "ADMIN_EMAIL=$AdminEmail",
    "OTP_FROM=no-reply@vijaysupermall.local",
    "SMTP_HOST=localhost",
    "SMTP_PORT=587",
    "SMTP_USER=",
    "SMTP_PASSWORD=",
    "",
    "# ---- secrets (random, made on this PC) ----",
    "JWT_SECRET=$(Secret 48)",
    "OTP_PEPPER=$(Secret 32)",
    "CONFIG_ENCRYPTION_KEY=$(Secret 32)",
    "",
    "# ---- database (the PostgreSQL service VijayMallDB, this PC only) ----",
    "DB_URL=jdbc:postgresql://127.0.0.1:$DbPort/mall",
    "DB_USER=mall",
    "DB_PASSWORD=$dbPw",
    "",
    "# ---- network ----",
    "# The app is served by the backend itself, so the browser needs no CORS.",
    "CORS_ORIGINS=",
    "server.port=$WebPort",
    "MANAGEMENT_PORT=$MgmtPort",
    "management.server.address=127.0.0.1",
    "",
    "# ---- folders ----",
    "IMAGES_DIR=$(Fwd (Join-Path $Data 'images'))",
    "FILES_DIR=$(Fwd (Join-Path $Data 'files'))",
    "LOG_DIR=$(Fwd $Logs)",
    "logging.file.name=$(Fwd (Join-Path $Logs 'mall.log'))",
    "LOG_RETENTION_DAYS=30",
    "",
    "# ---- payments (or set them on the admin config screen) ----",
    "RAZORPAY_KEY_ID=",
    "RAZORPAY_KEY_SECRET=",
    "RAZORPAY_WEBHOOK_SECRET="
  ) | Set-Content -Path $Props -Encoding ASCII
} else {
  Log "Keeping the existing settings: $Props"
}
# settings an older install may lack (keeps everything else as the owner left it)
$have = Get-Content $Props
foreach ($kv in @("server.port=$WebPort", "MANAGEMENT_PORT=$MgmtPort", "management.server.address=127.0.0.1")) {
  $k = $kv.Split("=")[0]
  if (-not ($have | Where-Object { $_ -match "^\s*$([regex]::Escape($k))\s*=" })) { Add-Content -Path $Props -Value $kv -Encoding ASCII; Log "Added setting $kv" }
}
# the master password (sensitive settings): only its one-way hash is kept
if ($MasterPasswordFile) {
  $hash = & (Join-Path $PSScriptRoot "hash-master.ps1") -PasswordFile $MasterPasswordFile
  if ($hash) {
    $kept = @(Get-Content $Props | Where-Object { $_ -notmatch "^\s*MASTER_PASSWORD_HASH\s*=" })
    ($kept + "MASTER_PASSWORD_HASH=$hash") | Set-Content -Path $Props -Encoding ASCII
    Log "Master password set."
  }
}
if (-not (Test-Path $SuperPw)) { Secret 24 -Hex | Set-Content -Path $SuperPw -Encoding ASCII -NoNewline }
Lock-Folder $Config
Lock-Folder $Updates                                               # holds the installer that SYSTEM runs: nobody else may write there
$dbPassword = Read-Prop "DB_PASSWORD"
if (-not $dbPassword) { Fail "DB_PASSWORD is missing from $Props" }

# ---- 3. PostgreSQL ----
$NetSvc = "*S-1-5-20:(OI)(CI)F"                                    # NT AUTHORITY\NETWORK SERVICE runs the database
if (-not (Test-Path (Join-Path $PgData "PG_VERSION"))) {
  Log "Creating the database (first install)..."
  if (Test-Path $PgData) { Remove-Item -Recurse -Force $PgData }    # a half-made folder from a failed attempt
  # initdb drops the Administrators rights on purpose (PostgreSQL never runs as an administrator), so it acts as the plain user:
  # give that user the empty data folder, and the password through a private temporary file of its own (deleted right after)
  $me = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
  New-Item -ItemType Directory -Force $PgData | Out-Null
  $null = Run "icacls.exe" @($PgData, "/grant", "*${me}:(OI)(CI)F", "/C", "/Q")
  $pwTmp = [IO.Path]::GetTempFileName()
  try {
    (Get-Content $SuperPw -Raw).Trim() | Set-Content -Path $pwTmp -Encoding ASCII -NoNewline
    $code = Run (Join-Path $Pg "initdb.exe") @("-D", $PgData, "-U", "postgres", "--pwfile=$pwTmp", "-E", "UTF8",
      "--locale-provider=icu", "--icu-locale=en-IN", "--locale=C", "--auth-local=scram-sha-256", "--auth-host=scram-sha-256")
  } finally { Remove-Item -Force $pwTmp -ErrorAction SilentlyContinue }
  if ($code -ne 0) { Fail "initdb failed (exit $code)." }
  Add-Content -Path (Join-Path $PgData "postgresql.conf") -Encoding ASCII -Value @(
    "", "# ---- Vijay Super Mall ----",
    "port = $DbPort",
    "listen_addresses = 'localhost'",
    "max_connections = 100",
    "shared_buffers = 256MB",
    "effective_cache_size = 768MB",
    "random_page_cost = 1.1",
    "logging_collector = on",
    "log_directory = 'log'",
    "log_filename = 'postgresql-%a.log'",
    "log_truncate_on_rotation = on",
    "log_rotation_age = 1d",
    "timezone = 'UTC'")
}
Lock-Folder $PgData $NetSvc

# an uninstall just before this can leave the old service half removed while some program still has it open
for ($i = 0; $i -lt 30; $i++) {
  if ((Get-ItemProperty "HKLM:\SYSTEM\CurrentControlSet\Services\$DbSvc" -ErrorAction SilentlyContinue).DeleteFlag -ne 1) { break }
  if ($i -eq 0) { Log "Waiting for Windows to finish removing the old database service..." }
  Start-Sleep -Seconds 1
}
if ($i -ge 30) { Fail "Windows has not finished removing the old database service. Restart the PC, then run this installer again." }

# registered once; an upgrade keeps the service (deleting and re-creating a service at once can fail: "marked for deletion")
if (-not (Get-Service -Name $DbSvc -ErrorAction SilentlyContinue)) {
  $code = Run (Join-Path $Pg "pg_ctl.exe") @("register", "-N", $DbSvc, "-U", "NT AUTHORITY\NetworkService", "-D", $PgData, "-S", "auto", "-w")
  if ($code -ne 0) { Fail "Could not register the database service (exit $code)." }
}
$null = Run "sc.exe" @("description", $DbSvc, "Vijay Super Mall database (PostgreSQL, port $DbPort, this PC only)")
$null = Run "sc.exe" @("failure", $DbSvc, "reset=", "3600", "actions=", "restart/10000/restart/10000/restart/60000")
Log "Starting the database service..."
Start-Service -Name $DbSvc
if (-not (Wait-Port $DbPort 60)) { Fail "The database did not start. See $PgData\log" }

# the shop's database and login (only made when missing, so upgrades keep the data)
$env:PGPASSWORD = (Get-Content $SuperPw -Raw).Trim()
$psql = Join-Path $Pg "psql.exe"
$base = @("-h", "127.0.0.1", "-p", "$DbPort", "-U", "postgres", "-v", "ON_ERROR_STOP=1", "-tAq")
$old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
$hasRole = (& $psql @base -d postgres -c "SELECT 1 FROM pg_roles WHERE rolname='mall'" 2>&1 | Out-String).Trim()
$hasDb   = (& $psql @base -d postgres -c "SELECT 1 FROM pg_database WHERE datname='mall'" 2>&1 | Out-String).Trim()
$ErrorActionPreference = $old
if ($hasRole -ne "1") {
  Log "Creating the database login 'mall'..."
  if ((Run $psql ($base + @("-d", "postgres", "-c", "CREATE ROLE mall LOGIN PASSWORD '$dbPassword'"))) -ne 0) { Fail "Could not create the database login." }
} else {
  # keep the login's password the same as the settings file (repairs a settings file that was restored or edited)
  $null = Run $psql ($base + @("-d", "postgres", "-c", "ALTER ROLE mall PASSWORD '$dbPassword'"))
}
if ($hasDb -ne "1") {
  Log "Creating the database 'mall'..."
  if ((Run $psql ($base + @("-d", "postgres", "-c", "CREATE DATABASE mall OWNER mall"))) -ne 0) { Fail "Could not create the database." }
} else {
  # an upgrade may bring database changes: keep a copy of the data from just before
  Log "Backing up the database before the upgrade..."
  & (Join-Path $PSScriptRoot "backup-db.ps1") -Tag "before-upgrade"
}
Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue    # backup-db.ps1 may have cleared it already

# ---- 4. the backend (Java) + web app as a Windows service, through WinSW ----
$svcDir = Join-Path $App "service"
$svcExe = Join-Path $svcDir "$AppSvc.exe"
$svcXml = Join-Path $svcDir "$AppSvc.xml"
$java   = Join-Path $App "runtime\bin\java.exe"
$jar    = Join-Path $App "app\mall-api.jar"
$web    = Join-Path $App "web"
foreach ($f in $java, $jar, (Join-Path $web "index.html"), $svcExe) { if (-not (Test-Path $f)) { Fail "Missing file $f - run the installer again." } }
@"
<service>
  <id>$AppSvc</id>
  <name>Vijay Super Mall - server</name>
  <description>Vijay Super Mall backend and web app (http://this-pc:$WebPort). Needs the VijayMallDB service.</description>
  <executable>$java</executable>
  <arguments>-XX:MaxRAMPercentage=25 -Dfile.encoding=UTF-8 -Duser.timezone=UTC -jar "$jar" "--spring.config.additional-location=file:$(Fwd $Config)/" "--app.web-dir=$(Fwd $web)" "--app.update.dir=$(Fwd $Updates)" "--app.update.task=$UpdateTask"</arguments>
  <workingdirectory>$Data</workingdirectory>
  <depend>$DbSvc</depend>
  <startmode>Automatic</startmode>
  <onfailure action="restart" delay="10 sec"/>
  <onfailure action="restart" delay="30 sec"/>
  <resetfailure>1 hour</resetfailure>
  <stoptimeout>40 sec</stoptimeout>
  <logpath>$Logs</logpath>
  <log mode="roll-by-size">
    <sizeThreshold>10240</sizeThreshold>
    <keepFiles>5</keepFiles>
  </log>
</service>
"@ | Set-Content -Path $svcXml -Encoding UTF8
# WinSW reads the XML each time the service starts: an upgrade only rewrites it, the service itself stays
if (-not (Get-Service -Name $AppSvc -ErrorAction SilentlyContinue)) {
  if ((Run $svcExe @("install")) -ne 0) { Fail "Could not register the server service." }
}
Log "Starting the server service..."
Start-Service -Name $AppSvc

# ---- 5. firewall, daily backup ----
Get-NetFirewallRule -DisplayName "Vijay Super Mall server" -ErrorAction SilentlyContinue | Remove-NetFirewallRule
New-NetFirewallRule -DisplayName "Vijay Super Mall server" -Description "Lets the shop's other PCs open the app on port $WebPort" `
  -Direction Inbound -Protocol TCP -LocalPort $WebPort -Action Allow -Profile Any | Out-Null
Log "Firewall: port $WebPort open for the shop's other PCs."

$taskAction  = New-ScheduledTaskAction -Execute "powershell.exe" -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$(Join-Path $PSScriptRoot 'backup-db.ps1')`""
$taskTrigger = New-ScheduledTaskTrigger -Daily -At "22:30"
$taskSet     = New-ScheduledTaskSettingsSet -StartWhenAvailable -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit (New-TimeSpan -Hours 2)
Register-ScheduledTask -TaskName "Vijay Super Mall backup" -Action $taskAction -Trigger $taskTrigger -Settings $taskSet `
  -User "NT AUTHORITY\SYSTEM" -RunLevel Highest -Force | Out-Null
# "Update now" in the app starts this task; it has no schedule of its own. While an update runs, this very script is a part of it: the task is left alone then.
$task = Get-ScheduledTask -TaskName $UpdateTask -ErrorAction SilentlyContinue
if (-not $task -or $task.State -ne "Running") {
  $updAction = New-ScheduledTaskAction -Execute "powershell.exe" -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$(Join-Path $PSScriptRoot 'run-update.ps1')`""
  $updSet    = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit (New-TimeSpan -Hours 1)
  Register-ScheduledTask -TaskName $UpdateTask -Action $updAction -Settings $updSet -User "NT AUTHORITY\SYSTEM" -RunLevel Highest -Force | Out-Null
}
Log "Daily database backup at 22:30 into $Backups (the last 14 are kept)."

# ---- 6. wait until the server answers (the first start creates all the tables: 1-3 minutes) ----
Log "Waiting for the server to be ready (first start takes 1-3 minutes)..."
$ok = $false
for ($i = 0; $i -lt 90; $i++) {
  try {
    $r = Invoke-WebRequest -UseBasicParsing -TimeoutSec 5 "http://127.0.0.1:$MgmtPort/actuator/health"
    # RawContent: Windows PowerShell 5.1 gives .Content as bytes for the actuator's own JSON content type
    if ($r.StatusCode -eq 200 -and [string]$r.RawContent -match '"UP"') { $ok = $true; break }
  } catch { }
  Start-Sleep -Seconds 4
}
if (-not $ok) { Fail "The server did not become ready in 6 minutes. See $Logs\mall.log and $Logs\$AppSvc.err.log" }
try { $null = Invoke-WebRequest -UseBasicParsing -TimeoutSec 10 "http://127.0.0.1:$WebPort/" } catch { Fail "The server is up but the app page does not open: $_" }

$ips = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
  Where-Object { $_.IPAddress -notlike "127.*" -and $_.IPAddress -notlike "169.254.*" -and $_.PrefixOrigin -ne "WellKnown" } |
  Select-Object -ExpandProperty IPAddress
$addr = @("This PC:   http://localhost:$WebPort") + ($ips | ForEach-Object { "Other PCs: http://${_}:$WebPort" }) + @("PC name:   http://$($env:COMPUTERNAME):$WebPort")
$addr | Set-Content -Path (Join-Path $Data "server-address.txt") -Encoding ASCII
Log "Server is UP."
$addr | ForEach-Object { Log "  $_" }
exit 0
