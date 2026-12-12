# Vijay Super Mall - removes the services, firewall rule and backup task (run by the uninstaller).
# The shop's data in C:\ProgramData\VijaySuperMall is NOT touched here; the uninstaller asks about it separately.
$ErrorActionPreference = "Continue"
$App = Split-Path -Parent $PSScriptRoot
$svcExe = Join-Path $App "service\VijayMallServer.exe"
if (Get-Service -Name VijayMallServer -ErrorAction SilentlyContinue) {
  Stop-Service -Name VijayMallServer -Force
  if (Test-Path $svcExe) { & $svcExe uninstall | Out-Null } else { sc.exe delete VijayMallServer | Out-Null }
}
if (Get-Service -Name VijayMallDB -ErrorAction SilentlyContinue) {
  Stop-Service -Name VijayMallDB -Force
  $pgctl = Join-Path $App "pgsql\bin\pg_ctl.exe"
  if (Test-Path $pgctl) { & $pgctl unregister -N VijayMallDB 2>&1 | Out-Null } else { sc.exe delete VijayMallDB | Out-Null }
}
# a Java or PostgreSQL process of this install that is still alive would keep its files locked
Get-Process java, postgres -ErrorAction SilentlyContinue | Where-Object { $_.Path -and $_.Path.StartsWith($App, "OrdinalIgnoreCase") } | Stop-Process -Force
Get-NetFirewallRule -DisplayName "Vijay Super Mall server" -ErrorAction SilentlyContinue | Remove-NetFirewallRule
Unregister-ScheduledTask -TaskName "Vijay Super Mall backup" -Confirm:$false -ErrorAction SilentlyContinue
Unregister-ScheduledTask -TaskName "Vijay Super Mall update" -Confirm:$false -ErrorAction SilentlyContinue
exit 0
