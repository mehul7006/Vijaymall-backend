# Vijay Super Mall - database backup. Runs every day at 22:30 (scheduled task "Vijay Super Mall backup") and before every upgrade.
# Writes C:\ProgramData\VijaySuperMall\backups\mall-<date>.dump and keeps the newest 14 daily copies.
# Restore one (as Administrator, with the server service stopped):
#   "C:\Program Files\VijaySuperMall\pgsql\bin\pg_restore.exe" -h 127.0.0.1 -p 55432 -U mall -d mall --clean --if-exists <file>.dump
param([string]$Tag = "daily")
$ErrorActionPreference = "Stop"
$App     = Split-Path -Parent $PSScriptRoot
$Data    = Join-Path $env:ProgramData "VijaySuperMall"
$Props   = Join-Path $Data "config\application.properties"
$Backups = Join-Path $Data "backups"
New-Item -ItemType Directory -Force -Path $Backups | Out-Null
$pw = $null
foreach ($l in Get-Content $Props) { if ($l -match '^\s*DB_PASSWORD\s*=(.*)$') { $pw = $Matches[1].Trim() } }
$file = Join-Path $Backups ("mall-{0}-{1}.dump" -f (Get-Date -Format "yyyy-MM-dd_HHmm"), $Tag)
$env:PGPASSWORD = $pw
$ErrorActionPreference = "Continue"
& (Join-Path $App "pgsql\bin\pg_dump.exe") -h 127.0.0.1 -p 55432 -U mall -d mall -Fc -f $file 2>&1 |
  Add-Content -Path (Join-Path $Data "logs\backup.log")
$code = $LASTEXITCODE
Remove-Item Env:PGPASSWORD
Add-Content -Path (Join-Path $Data "logs\backup.log") -Value ("{0}  backup {1} -> {2} (exit {3})" -f (Get-Date -Format s), $Tag, $file, $code)
# keep the newest 14 daily backups (upgrade backups are kept until removed by hand)
Get-ChildItem $Backups -Filter "mall-*-daily.dump" | Sort-Object LastWriteTime -Descending | Select-Object -Skip 14 | Remove-Item -Force
exit $code
