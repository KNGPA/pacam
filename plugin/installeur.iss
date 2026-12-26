; Installateur Windows du plugin PACAM
#ifndef Version
  #define Version "1.0.0"
#endif
[Setup]
AppId={{6B0B2B0E-6A57-4C0B-9B7D-5CA0ACA35757}
AppName=PACAM pour OBS
AppVersion={#Version}
AppPublisher=PACAM
DefaultDirName={commonappdata}\obs-studio\plugins\pacam
DisableDirPage=yes
DisableProgramGroupPage=yes
OutputBaseFilename=PACAM-OBS-Installateur
OutputDir=..\dist
Compression=lzma2
SolidCompression=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
PrivilegesRequired=admin
CloseApplications=yes
RestartApplications=no
UninstallDisplayName=PACAM pour OBS
WizardStyle=modern

[Languages]
Name: "fr"; MessagesFile: "compiler:Languages\French.isl"

[Files]
Source: "..\stage\bin\64bit\*"; DestDir: "{app}\bin\64bit"; Flags: ignoreversion
Source: "..\stage\data\*"; DestDir: "{app}\data"; Flags: ignoreversion recursesubdirs

[Messages]
fr.FinishedLabel=PACAM est installé.%n%nOuvre (ou relance) OBS, puis dans « Sources » clique sur + et choisis « PACAM (caméra du téléphone) ».

[Code]
procedure StopAdb;
var
  R: Integer;
  P: String;
begin
  P := ExpandConstant('{commonappdata}\obs-studio\plugins\pacam\data\adb\adb.exe');
  if FileExists(P) then
    Exec(P, 'kill-server', '', SW_HIDE, ewWaitUntilTerminated, R);
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  StopAdb;
  Result := '';
end;

procedure CurUninstallStepChanged(Step: TUninstallStep);
begin
  if Step = usUninstall then
    StopAdb;
end;
