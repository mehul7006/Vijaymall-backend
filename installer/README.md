# Windows installer

Builds `output\VijaySuperMall-Setup-<version>.exe`: database, server, web app and the Windows program in one Setup.
Setting up the shop, WhatsApp, card machine, printers and publishing an update: see `GUIDE.html`.

Build: raise `VERSION`, write `RELEASE_NOTES.txt`, run `build-installer.bat`. Add `-Apk` to `build-installer.ps1` for the Android app.

The build PC needs JDK 27, Maven and Flutter (their paths are at the top of `build-installer.ps1`), the app's source, and these
downloads in `tools`, which are too big for git:

| Place | What |
|---|---|
| `tools\dl\pgsql.zip` | PostgreSQL 18 Windows x64 binaries (zip) |
| `tools\dl\WinSW-x64.exe` | WinSW, runs the server as a Windows service |
| `tools\innosetup\` | Inno Setup 6, installed into this folder |
| `tools\webview2-<version>\` | The NuGet package Microsoft.Web.WebView2, unpacked |

Updates are signed with a private key that is kept outside git, in `%USERPROFILE%\.vijay-mall`. Never add it here.
