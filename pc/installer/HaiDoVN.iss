; Bộ cài Hải đồ VN cho Windows (Inno Setup 6). Biên dịch: ISCC /DAppVer=1.33 pc\installer\HaiDoVN.iss
#ifndef AppVer
  #define AppVer "0.0"
#endif
[Setup]
AppId={{6D1E0B52-8C3A-4F0B-9E57-5B0A7C2D41F8}
AppName=Hải đồ VN
AppVersion={#AppVer}
AppVerName=Hải đồ VN {#AppVer}
AppPublisher=Mr Công
VersionInfoVersion={#AppVer}
; cài cho riêng người dùng hiện tại nên không cần quyền quản trị
PrivilegesRequired=lowest
DefaultDirName={localappdata}\Programs\HaiDoVN
DisableProgramGroupPage=yes
DisableDirPage=auto
OutputDir=..\..\dist
OutputBaseFilename=HaiDoVN-Setup-{#AppVer}
SetupIconFile=..\icon.ico
UninstallDisplayIcon={app}\HaiDoVN.exe
UninstallDisplayName=Hải đồ VN
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
CloseApplications=force
RestartApplications=no

[Languages]
Name: "vi"; MessagesFile: "Vietnamese.isl"

[Tasks]
Name: "desktopicon"; Description: "Tạo biểu tượng ngoài màn hình"

; cập nhật đè: bỏ thư viện của bản cũ. Dữ liệu người dùng nằm ở %APPDATA%\HaiDoVN, không bị đụng tới
[InstallDelete]
Type: filesandordirs; Name: "{app}\_internal"

[Files]
Source: "..\..\dist\HaiDoVN\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "..\..\dist\webview2\MicrosoftEdgeWebview2Setup.exe"; DestDir: "{tmp}"; Flags: deleteafterinstall; Check: NeedWebView2

[Icons]
Name: "{autoprograms}\Hải đồ VN"; Filename: "{app}\HaiDoVN.exe"
Name: "{autodesktop}\Hải đồ VN"; Filename: "{app}\HaiDoVN.exe"; Tasks: desktopicon

[Run]
Filename: "{tmp}\MicrosoftEdgeWebview2Setup.exe"; Parameters: "/silent /install"; StatusMsg: "Đang cài Microsoft WebView2 (cần mạng)…"; Check: NeedWebView2; Flags: waituntilterminated
Filename: "{app}\HaiDoVN.exe"; Description: "Mở Hải đồ VN"; Flags: nowait postinstall skipifsilent
; khách bấm "Cập nhật ngay" trong app (app gọi bộ cài với /SILENT /UPDATE=1): cài xong tự mở lại
Filename: "{app}\HaiDoVN.exe"; Flags: nowait; Check: IsUpdate

[Code]
const WV = 'Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}';
function Has(Root: Integer; Key: String): Boolean;
var V: String;
begin
  Result := RegQueryStringValue(Root, Key, 'pv', V) and (V <> '') and (V <> '0.0.0.0');
end;
function IsUpdate: Boolean;
begin
  Result := WizardSilent and (ExpandConstant('{param:UPDATE|0}') = '1');
end;
function NeedWebView2: Boolean;
begin
  Result := not (Has(HKLM, 'SOFTWARE\WOW6432Node\' + WV) or Has(HKLM, 'SOFTWARE\' + WV) or Has(HKCU, 'Software\' + WV));
end;
