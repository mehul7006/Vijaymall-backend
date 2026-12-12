# Builds desktop\bin\VijaySuperMall.exe (+ the WebView2 DLLs it needs) with the C# compiler built into Windows (.NET Framework 4.8).
param([string]$Version = (Get-Content (Join-Path $PSScriptRoot "..\VERSION") -TotalCount 1).Trim())
$ErrorActionPreference = "Stop"
$Here = $PSScriptRoot
$Java = Join-Path $env:USERPROFILE ".jdks\openjdk-27.0.1.0.3\bin\java.exe"
$Key  = Join-Path $Here "..\..\src\main\resources\update-public-key.pem"
$Wv   = Get-ChildItem (Join-Path $Here "..\tools") -Directory -Filter "webview2-*" | Sort-Object Name | Select-Object -Last 1
if (-not $Wv) { throw "WebView2 SDK missing: unzip the Microsoft.Web.WebView2 NuGet package into installer\tools\webview2-<version>" }
$Lib  = Join-Path $Wv.FullName "lib\net462"
$Bin  = Join-Path $Here "bin"
New-Item -ItemType Directory -Force $Bin | Out-Null
# generated sources: the version, and the public key that updates must be signed with (the same one the server checks)
$Gen = Join-Path $Here "generated"
New-Item -ItemType Directory -Force $Gen | Out-Null
"[assembly: System.Reflection.AssemblyVersion(`"$Version.0`")]`r`n[assembly: System.Reflection.AssemblyFileVersion(`"$Version.0`")]" |
  Set-Content (Join-Path $Gen "AssemblyInfo.cs") -Encoding UTF8
& $Java (Join-Path $Here "..\signing\SignRelease.java") csharp $Key (Join-Path $Gen "UpdateKey.cs")
if ($LASTEXITCODE -ne 0) { throw "Could not write UpdateKey.cs" }
$csc  = Join-Path $env:WINDIR "Microsoft.NET\Framework64\v4.0.30319\csc.exe"
& $csc /nologo /target:winexe /platform:x64 /optimize+ /out:"$Bin\VijaySuperMall.exe" `
  /win32icon:"$Here\..\assets\app.ico" /win32manifest:"$Here\app.manifest" `
  /r:"$Lib\Microsoft.Web.WebView2.Core.dll" /r:"$Lib\Microsoft.Web.WebView2.WinForms.dll" `
  /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:Microsoft.VisualBasic.dll /r:System.Web.Extensions.dll `
  "$Here\VijaySuperMall.cs" "$Here\Printing.cs" "$Here\Updater.cs" "$Gen\AssemblyInfo.cs" "$Gen\UpdateKey.cs"
if ($LASTEXITCODE -ne 0) { throw "C# compile failed" }
Copy-Item "$Lib\Microsoft.Web.WebView2.Core.dll", "$Lib\Microsoft.Web.WebView2.WinForms.dll", (Join-Path $Wv.FullName "runtimes\win-x64\native\WebView2Loader.dll") $Bin
Get-ChildItem $Bin | Format-Table Name, Length
