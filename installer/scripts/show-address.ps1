# Shows the address the shop's other PCs use to open the app (Start menu: "Vijay Super Mall - server address").
Add-Type -AssemblyName PresentationFramework
$f = Join-Path $env:ProgramData "VijaySuperMall\server-address.txt"
$ips = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
  Where-Object { $_.IPAddress -notlike "127.*" -and $_.IPAddress -notlike "169.254.*" -and $_.PrefixOrigin -ne "WellKnown" } |
  Select-Object -ExpandProperty IPAddress
$svc = Get-Service VijayMallServer -ErrorAction SilentlyContinue
$state = if ($svc) { $svc.Status } else { "not installed" }
$lines = @("Server: $state", "", "On the other PCs, install Vijay Super Mall as 'Extra PC' and enter one of:") +
  ($ips | ForEach-Object { "    $_" }) + @("    $($env:COMPUTERNAME)  (the PC name)", "", "Or open in a browser:  http://<address>:8765")
[System.Windows.MessageBox]::Show(($lines -join "`r`n"), "Vijay Super Mall - server address") | Out-Null
