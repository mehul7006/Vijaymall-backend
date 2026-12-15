; Vijay Super Mall - Windows installer (Inno Setup 6). Build it with build-installer.bat, not by hand: that script fills build\stage first.
; One Setup.exe, two choices on the second page:
;   Main PC   - database (PostgreSQL) + backend + web app, as Windows services that start with Windows. Install this on ONE PC.
;   Extra PC  - only the desktop program, which shows the main PC's app (http://<main-pc>:8765). Any number of PCs, all on the same data.

#define AppName "Vijay Super Mall"
#ifndef AppVersion
  #define AppVersion "1.0.0"
#endif
#ifndef Stage
  #define Stage "build\stage"
#endif

[Setup]
AppId={{6F1E7C2A-5B8D-4E1F-9A3C-2D7B91E4A001}
AppName={#AppName}
AppVersion={#AppVersion}
AppPublisher=Vijay Super Mall
DefaultDirName={autopf}\VijaySuperMall
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
PrivilegesRequired=admin
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
OutputDir=output
OutputBaseFilename=VijaySuperMall-Setup-{#AppVersion}
SetupIconFile={#Stage}\app.ico
UninstallDisplayIcon={app}\app.ico
Compression=lzma2/max
SolidCompression=yes
LZMAUseSeparateProcess=yes
WizardStyle=modern
CloseApplications=no
RestartApplications=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Files]
Source: "{#Stage}\app.ico";       DestDir: "{app}"; Flags: ignoreversion
; ---- every PC: the desktop program (the app in its own window) ----
Source: "{#Stage}\desktop\*";     DestDir: "{app}"; Flags: ignoreversion
; ---- main PC only ----
Source: "{#Stage}\runtime\*";     DestDir: "{app}\runtime"; Flags: ignoreversion recursesubdirs createallsubdirs; Check: IsServer
Source: "{#Stage}\pgsql\*";       DestDir: "{app}\pgsql";   Flags: ignoreversion recursesubdirs createallsubdirs; Check: IsServer
Source: "{#Stage}\app\*";         DestDir: "{app}\app";     Flags: ignoreversion recursesubdirs createallsubdirs; Check: IsServer
Source: "{#Stage}\service\*";     DestDir: "{app}\service"; Flags: ignoreversion; Check: IsServer
Source: "{#Stage}\scripts\*";     DestDir: "{app}\scripts"; Flags: ignoreversion; Check: IsServer
; the web app is replaced whole on an upgrade (old build files must not linger)
Source: "{#Stage}\web\*";         DestDir: "{app}\web";     Flags: ignoreversion recursesubdirs createallsubdirs; Check: IsServer

[InstallDelete]
; the desktop program that was still open during an earlier silent update (see PrepareToInstall)
Type: files; Name: "{app}\*.old"
Type: filesandordirs; Name: "{app}\web"
Type: filesandordirs; Name: "{app}\app"

[Icons]
Name: "{group}\{#AppName}";        Filename: "{app}\VijaySuperMall.exe"; WorkingDir: "{app}"
Name: "{autodesktop}\{#AppName}";  Filename: "{app}\VijaySuperMall.exe"; WorkingDir: "{app}"
Name: "{group}\{#AppName} - server address"; Filename: "powershell.exe"; \
  Parameters: "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File ""{app}\scripts\show-address.ps1"""; IconFilename: "{app}\app.ico"; Check: IsServer
Name: "{group}\{#AppName} - backups folder"; Filename: "{commonappdata}\VijaySuperMall\backups"; Check: IsServer
Name: "{group}\{#AppName} - logs folder";    Filename: "{commonappdata}\VijaySuperMall\logs"; Check: IsServer
Name: "{group}\Uninstall {#AppName}";        Filename: "{uninstallexe}"

[Registry]
; remembered for upgrades: the same choice and address are offered again
Root: HKLM; Subkey: "Software\VijaySuperMall"; ValueType: string; ValueName: "Mode";       ValueData: "{code:ModeName}"; Flags: uninsdeletekey
Root: HKLM; Subkey: "Software\VijaySuperMall"; ValueType: string; ValueName: "ServerUrl";  ValueData: "{code:AppUrl}"
Root: HKLM; Subkey: "Software\VijaySuperMall"; ValueType: string; ValueName: "AdminEmail"; ValueData: "{code:AdminEmail}"; Check: IsServer

[Run]
Filename: "{app}\VijaySuperMall.exe"; Description: "Open {#AppName} now"; Flags: postinstall nowait skipifsilent; Check: SetupOk

[UninstallDelete]
Type: files; Name: "{app}\*.old"

[UninstallRun]
Filename: "powershell.exe"; Parameters: "-NoProfile -ExecutionPolicy Bypass -File ""{app}\scripts\remove-server.ps1"""; \
  Flags: runhidden waituntilterminated; RunOnceId: "RemoveServer"; Check: IsServerInstalled

[Code]
var
  ModePage: TInputOptionWizardPage;
  ServerPage: TInputQueryWizardPage;
  ClientPage: TInputQueryWizardPage;
  MasterPage: TInputQueryWizardPage;
  SetupFailed: Boolean;

function PrevValue(Name, Default: String): String;
begin
  if not RegQueryStringValue(HKLM, 'Software\VijaySuperMall', Name, Result) then Result := Default;
end;

function IsServer: Boolean;
begin
  Result := ModePage.SelectedValueIndex = 0;
end;

function IsServerInstalled: Boolean;
begin
  Result := FileExists(ExpandConstant('{app}\scripts\remove-server.ps1'));
end;

function ModeName(Param: String): String;
begin
  if IsServer then Result := 'server' else Result := 'client';
end;

function AdminEmail(Param: String): String;
begin
  Result := Trim(ServerPage.Values[0]);
end;

{ "192.168.1.10", "SHOP-PC", "http://shop-pc:8765/" ... all become http://host:port/ }
function AppUrl(Param: String): String;
var
  S: String;
begin
  if IsServer then begin
    Result := 'http://localhost:8765/';
    exit;
  end;
  S := Trim(ClientPage.Values[0]);
  if Pos('://', S) = 0 then S := 'http://' + S;
  if S[Length(S)] = '/' then S := Copy(S, 1, Length(S) - 1);
  { add :8765 when no port was given (a ':' after the "http://" part) }
  if Pos(':', Copy(S, Pos('://', S) + 3, Length(S))) = 0 then S := S + ':8765';
  Result := S + '/';
end;

function SetupOk: Boolean;
begin
  Result := not SetupFailed;
end;

procedure InitializeWizard;
begin
  ModePage := CreateInputOptionPage(wpWelcome, 'What is this PC?',
    'Install the main PC first, then the other PCs.',
    'All PCs work on the same data, kept on the main PC.', True, False);
  ModePage.Add('Main PC - keeps the database and runs the server (install on ONE PC only)');
  ModePage.Add('Extra PC - billing counter / office PC that connects to the main PC');
  if PrevValue('Mode', 'server') = 'client' then ModePage.SelectedValueIndex := 1 else ModePage.SelectedValueIndex := 0;

  ServerPage := CreateInputQueryPage(ModePage.ID, 'Shop owner',
    'Who is the first administrator?',
    'This e-mail address signs in as admin. Test mode: the login code is always 12345.');
  ServerPage.Add('Admin e-mail:', False);
  ServerPage.Values[0] := PrevValue('AdminEmail', 'admin@vijaysupermall.local');

  MasterPage := CreateInputQueryPage(ServerPage.ID, 'Master password',
    'Protects the payment, WhatsApp and update settings',
    'In the app, a signed-in admin taps the version number 7 times and types this password to open those settings. 8 to 64 characters; ' +
    'letters, digits and signs of the English keyboard.' + #13#10#13#10 +
    'Installing again? Leave both boxes empty to keep the master password you have.');
  MasterPage.Add('Master password:', True);
  MasterPage.Add('The same once more:', True);

  ClientPage := CreateInputQueryPage(ModePage.ID, 'Main PC',
    'Where is the main PC?',
    'Type the main PC''s address. On the main PC, open the Start menu item "Vijay Super Mall - server address" to see it.' + #13#10 +
    'Example: 192.168.1.10  or  SHOP-PC');
  ClientPage.Add('Main PC address:', False);
  ClientPage.Values[0] := '';
  if PrevValue('Mode', '') = 'client' then
    ClientPage.Values[0] := PrevValue('ServerUrl', '');
end;

function ShouldSkipPage(PageID: Integer): Boolean;
begin
  Result := False;
  if (PageID = ServerPage.ID) or (PageID = MasterPage.ID) then Result := not IsServer;
  if PageID = ClientPage.ID then Result := IsServer;
end;

{ An earlier installation on this PC already has a master password. }
function HasMasterPassword: Boolean;
var
  Lines: TArrayOfString;
  I: Integer;
begin
  Result := False;
  if LoadStringsFromFile(ExpandConstant('{commonappdata}\VijaySuperMall\config\application.properties'), Lines) then
    for I := 0 to GetArrayLength(Lines) - 1 do
      if (Pos('MASTER_PASSWORD_HASH=', Lines[I]) = 1) and (Length(Lines[I]) > 30) then Result := True;
end;

{ '' when the two boxes are fine, else what is wrong. }
function MasterPasswordProblem: String;
var
  P: String;
  I: Integer;
begin
  Result := '';
  P := MasterPage.Values[0];
  if (P = '') and (MasterPage.Values[1] = '') then begin
    if not HasMasterPassword then Result := 'Please choose a master password.';
    exit;
  end;
  if P <> MasterPage.Values[1] then Result := 'The two passwords are not the same.'
  else if (Length(P) < 8) or (Length(P) > 64) then Result := 'The master password must have 8 to 64 characters.'
  else
    for I := 1 to Length(P) do
      if (Ord(P[I]) < 32) or (Ord(P[I]) > 126) then Result := 'Please use only letters, digits and signs of the English keyboard.';
end;

function NextButtonClick(CurPageID: Integer): Boolean;
var
  E: String;
begin
  Result := True;
  if (CurPageID = MasterPage.ID) and not WizardSilent then begin
    E := MasterPasswordProblem;
    if E <> '' then begin
      MsgBox(E, mbError, MB_OK);
      Result := False;
    end;
  end;
  if CurPageID = ServerPage.ID then begin
    E := Trim(ServerPage.Values[0]);
    if (Pos('@', E) < 2) or (Pos('.', E) = 0) or (Pos(' ', E) > 0) then begin
      MsgBox('Please type a valid e-mail address.', mbError, MB_OK);
      Result := False;
    end;
  end;
  if CurPageID = ClientPage.ID then begin
    if Trim(ClientPage.Values[0]) = '' then begin
      MsgBox('Please type the main PC''s address (for example 192.168.1.10).', mbError, MB_OK);
      Result := False;
    end;
  end;
end;

{ Moves a file of the desktop program aside. Windows allows that while the program runs, so an open app window (and the bill in it) survives. }
procedure MoveAside(Name: String);
var
  F: String;
  I: Integer;
begin
  F := ExpandConstant('{app}\') + Name;
  if not FileExists(F) then exit;
  for I := 1 to 20 do
    if not FileExists(F + '.' + IntToStr(I) + '.old') then begin
      RenameFile(F, F + '.' + IntToStr(I) + '.old');
      exit;
    end;
end;

{ An upgrade: stop the running server and database so their files can be replaced. }
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  Code: Integer;
begin
  Result := '';
  { an open app window holds its files. Update from inside the app: leave the window open. Someone running Setup: close it. }
  if WizardSilent then begin
    MoveAside('VijaySuperMall.exe');
    MoveAside('Microsoft.Web.WebView2.Core.dll');
    MoveAside('Microsoft.Web.WebView2.WinForms.dll');
    MoveAside('WebView2Loader.dll');
  end else
    Exec(ExpandConstant('{sys}\taskkill.exe'), '/F /IM VijaySuperMall.exe', '', SW_HIDE, ewWaitUntilTerminated, Code);
  { not "net stop": while the server is still closing it asks a Y/N question nobody can see, and Setup hangs for ever }
  Exec('powershell.exe', '-NoProfile -NonInteractive -ExecutionPolicy Bypass -Command "foreach ($n in ''VijayMallServer'',''VijayMallDB'') { ' +
    '$s = Get-Service $n -ErrorAction SilentlyContinue; if ($s) { Stop-Service $n -Force -ErrorAction SilentlyContinue; ' +
    'try { $s.WaitForStatus(''Stopped'', [TimeSpan]::FromSeconds(90)) } catch { } } }"', '', SW_HIDE, ewWaitUntilTerminated, Code);
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  Code: Integer;
  Params: String;
  PwFile: String;
begin
  if (CurStep = ssPostInstall) and IsServer then begin
    WizardForm.StatusLabel.Caption := 'Setting up the database and starting the server. The first time takes 2-4 minutes...';
    WizardForm.ProgressGauge.Style := npbstMarquee;
    Params := '-NoProfile -ExecutionPolicy Bypass -File "' + ExpandConstant('{app}\scripts\setup-server.ps1') + '"' +
              ' -AdminEmail "' + AdminEmail('') + '"';
    if MasterPage.Values[0] <> '' then begin
      { handed over in a file of Setup's private temporary folder, never on the command line; setup-server.ps1 deletes it }
      PwFile := ExpandConstant('{tmp}\master.txt');
      SaveStringToFile(PwFile, AnsiString(MasterPage.Values[0]), False);
      Params := Params + ' -MasterPasswordFile "' + PwFile + '"';
    end;
    if not Exec('powershell.exe', Params, '', SW_HIDE, ewWaitUntilTerminated, Code) or (Code <> 0) then begin
      SetupFailed := True;
      SuppressibleMsgBox('The server could not be started.' + #13#10#13#10 +
             'See the details in:' + #13#10 + ExpandConstant('{commonappdata}\VijaySuperMall\logs\setup.log') + #13#10#13#10 +
             'Fix the problem it names, then run this installer again (your data is kept).', mbCriticalError, MB_OK, IDOK);
    end;
    if MasterPage.Values[0] <> '' then DeleteFile(PwFile);
    WizardForm.ProgressGauge.Style := npbstNormal;
  end;
end;

function UpdateReadyMemo(Space, NewLine, MemoUserInfoInfo, MemoDirInfo, MemoTypeInfo, MemoComponentsInfo, MemoGroupInfo, MemoTasksInfo: String): String;
begin
  if IsServer then
    Result := 'This PC: MAIN PC' + NewLine +
      Space + 'Database, server and app, started automatically with Windows' + NewLine +
      Space + 'Admin: ' + AdminEmail('') + '  (login code 12345, test mode)' + NewLine +
      Space + 'Data: ' + ExpandConstant('{commonappdata}\VijaySuperMall') + NewLine + NewLine + MemoDirInfo
  else
    Result := 'This PC: EXTRA PC' + NewLine + Space + 'Opens ' + AppUrl('') + NewLine + NewLine + MemoDirInfo;
end;

{ Exit code 9 when the server did not start, so an update from inside the app knows. }
function GetCustomSetupExitCode: Integer;
begin
  if SetupFailed then Result := 9 else Result := 0;
end;

procedure CurPageChanged(CurPageID: Integer);
var
  S: AnsiString;
begin
  if (CurPageID = wpFinished) and IsServer and not SetupFailed then begin
    if LoadStringFromFile(ExpandConstant('{commonappdata}\VijaySuperMall\server-address.txt'), S) then
      WizardForm.FinishedLabel.Caption := 'The main PC is ready. Database and server start by themselves with Windows.' + #13#10#13#10 +
        String(S) + #13#10 + 'Sign in with ' + AdminEmail('') + ', code 12345.';
  end;
end;

{ Uninstall: the shop's data stays unless the user really wants it gone. }
procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  Data: String;
begin
  if CurUninstallStep = usPostUninstall then begin
    Data := ExpandConstant('{commonappdata}\VijaySuperMall');
    if DirExists(Data) and not UninstallSilent then
      if MsgBox('Also DELETE all shop data (database, product photos, backups) in' + #13#10 + Data + ' ?' + #13#10#13#10 +
                'Choose No to keep it (a new install will use it again).', mbConfirmation, MB_YESNO or MB_DEFBUTTON2) = IDYES then
        DelTree(Data, True, True, True);
  end;
end;
