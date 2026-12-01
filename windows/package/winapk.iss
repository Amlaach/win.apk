; winapk.iss -- the Win.apk installer (Inno Setup 6).
;
;   iscc /DSourceDir=<staged folder with jre> /DAppVersion=1.0.0 windows\package\winapk.iss
;
; Installs per user (no administrator rights) to %LOCALAPPDATA%\Programs\Win.apk,
; adds Win.apk to the Start menu (and the desktop if asked), opens .apk files
; with it, and uninstalls cleanly. Apps and their data live in
; %LOCALAPPDATA%\Win.apk and stay when Win.apk is uninstalled.
;
; Setup speaks English or Hebrew, chosen from the Windows display language
; without asking (Hebrew is laid out right to left, from Inno Setup's own
; Languages\Hebrew.isl). The file is UTF-8 with a BOM, which Inno Setup needs
; to read the Hebrew below. Inno Setup lays the Hebrew wizard's controls out
; right to left but leaves its title bar as in English; [Code] mirrors that too
; (the icon on the right, Close on the left), as a Hebrew Windows draws it.

#ifndef SourceDir
  #error Pass /DSourceDir=<the staged Win.apk folder>
#endif
#ifndef AppVersion
  #define AppVersion "0.1.0"
#endif
; The numeric part (1.1.0 of 1.1.0-rc1), for the file's version resource.
#ifndef AppNumber
  #define AppNumber "0.1.0"
#endif

[Setup]
AppId={{6E1B7C2A-5F3D-4C8B-9A0E-7D2F1A4B3C59}
AppName=Win.apk
AppVersion={#AppVersion}
AppVerName=Win.apk {#AppVersion}
AppPublisher=Win.apk
VersionInfoVersion={#AppNumber}
; The full version (1.1.0-rc1) as the installer's ProductVersion: the launcher's updater runs a downloaded
; installer only when this is the release's version (launcher/updates.h judge_setup).
VersionInfoProductTextVersion={#AppVersion}
DefaultDirName={localappdata}\Programs\Win.apk
DisableProgramGroupPage=yes
DisableDirPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
OutputBaseFilename=Win.apk-Setup
SetupIconFile=..\launcher\winapk.ico
UninstallDisplayIcon={app}\Win.apk.exe
UninstallDisplayName=Win.apk
WizardStyle=modern
; A fixed size: [Code] mirrors the Hebrew wizard's frame, and a resize would move its buttons back.
WizardResizable=no
Compression=lzma2/max
SolidCompression=yes
ChangesAssociations=yes
CloseApplications=yes
ShowLanguageDialog=no
LanguageDetectionMethod=uilanguage

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"
Name: "hebrew"; MessagesFile: "compiler:Languages\Hebrew.isl"

[CustomMessages]
english.DesktopIcon=Put Win.apk on the desktop
hebrew.DesktopIcon=הוספת Win.apk לשולחן העבודה
english.AppComment=Android apps on Windows
hebrew.AppComment=אפליקציות Android ב-Windows
english.FileTypeName=Android app
hebrew.FileTypeName=אפליקציית Android
english.OpenWinApk=Open Win.apk
hebrew.OpenWinApk=פתיחת Win.apk
english.Optimizing=Preparing the Android framework for faster app starts...
hebrew.Optimizing=מכין את מסגרת Android להפעלה מהירה של אפליקציות...
english.StoresGroup=Other parties' stores (anyone can publish apps in them, and Win.apk does not check them):
hebrew.StoresGroup=חנויות של צד שלישי (כל אחד יכול להעלות אליהן אפליקציות, ו-Win.apk לא בודק אותן):
english.StoreOgenPlay=OgenPlay (ogenplay.com)
hebrew.StoreOgenPlay=עוגן פליי (ogenplay.com)
english.AppLinks=Open app links in the app (sign-in links from e-mail, for example), with Win.apk's extension for Chrome or Edge
hebrew.AppLinks=פתיחת קישורים של אפליקציות באפליקציה (למשל קישורי התחברות מהמייל), עם התוסף של Win.apk ל-Chrome או ל-Edge

[Tasks]
Name: desktopicon; Description: "{cm:DesktopIcon}"
; App Links from the browser (launcher/app_links.h): the switch of Settings > Links, and the extension's store page
; opened once at the launcher's next start (BrowserAppLinksOffer). Off unless ticked; not ticked leaves the switch as it is.
Name: applinks; Description: "{cm:AppLinks}"; Flags: unchecked
; Third-party stores (launcher/third_party_stores.h): off unless ticked, the same switch as Settings > Stores. Not
; ticked leaves the switch as it is, so an update never turns off a store the user turned on.
Name: storeogenplay; Description: "{cm:StoreOgenPlay}"; GroupDescription: "{cm:StoresGroup}"; Flags: unchecked dontinheritcheck

[InstallDelete]
; The Java runtime is replaced whole: files an older one had and this one has
; not (other modules' DLLs, a second CDS archive) would otherwise stay.
Type: filesandordirs; Name: "{app}\jre"
; Win.apk's own API-36 platform table, which earlier builds shipped: AOSP's resources read
; bin\aosp\framework-res-34.apk now, and nothing reads this one (22.9 MB).
Type: files; Name: "{app}\bin\tools\framework-res.apk"

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion createallsubdirs

[Icons]
Name: "{userprograms}\Win.apk"; Filename: "{app}\Win.apk.exe"; Comment: "{cm:AppComment}"
Name: "{userdesktop}\Win.apk"; Filename: "{app}\Win.apk.exe"; Comment: "{cm:AppComment}"; Tasks: desktopicon

[Registry]
; .apk (and the bundles' extensions the launcher claims when no other program has them, register_file_types) is let
; go at uninstall only while it still names WinApk.Package: [Code] ReleaseFileType, not uninsdeletevalue, which would
; delete another program's claim too.
Root: HKCU; Subkey: "Software\Classes\.apk"; ValueType: string; ValueData: "WinApk.Package"
Root: HKCU; Subkey: "Software\Classes\WinApk.Package"; ValueType: string; ValueData: "{cm:FileTypeName}"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\WinApk.Package\DefaultIcon"; ValueType: string; ValueData: """{app}\Win.apk.exe"",0"
Root: HKCU; Subkey: "Software\Classes\WinApk.Package\shell\open\command"; ValueType: string; ValueData: """{app}\Win.apk.exe"" ""%1"""
; Each app file's own icon as its thumbnail in Explorer (bin\winapk-shell.dll, windows/shell/apk_thumbnail.cpp): the
; IThumbnailProvider key on the file type (removed with it), and its COM server, per user. The launcher writes the
; same keys at its start (register_file_types). No DisableProcessIsolation: the shell runs it in its own surrogate.
Root: HKCU; Subkey: "Software\Classes\WinApk.Package\ShellEx\{{e357fccd-a995-4576-b01f-234630154e96}"; ValueType: string; ValueData: "{{B5A3C1E2-7D4F-4C8B-9E61-2F0A8D3C5B17}"
Root: HKCU; Subkey: "Software\Classes\CLSID\{{B5A3C1E2-7D4F-4C8B-9E61-2F0A8D3C5B17}"; ValueType: string; ValueData: "Win.apk app file thumbnails"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\CLSID\{{B5A3C1E2-7D4F-4C8B-9E61-2F0A8D3C5B17}\InprocServer32"; ValueType: string; ValueData: "{app}\bin\winapk-shell.dll"
Root: HKCU; Subkey: "Software\Classes\CLSID\{{B5A3C1E2-7D4F-4C8B-9E61-2F0A8D3C5B17}\InprocServer32"; ValueType: string; ValueName: "ThreadingModel"; ValueData: "Apartment"
; The apps' shortcuts go with the uninstall (remove-shortcuts below) while the library stays: a reinstall's launcher
; then writes them all again (refresh_app_shortcuts), which it does once per ShortcutVersion.
Root: HKCU; Subkey: "Software\Win.apk"; ValueType: none; ValueName: "ShortcutVersion"; Flags: uninsdeletevalue
; The App Links box of the Tasks page: the switch (the launcher's browser_links_on) and the one-time offer.
Root: HKCU; Subkey: "Software\Win.apk"; ValueType: dword; ValueName: "BrowserAppLinks"; ValueData: 1; Tasks: applinks
Root: HKCU; Subkey: "Software\Win.apk"; ValueType: dword; ValueName: "BrowserAppLinksOffer"; ValueData: 1; Tasks: applinks
; The browsers' entries for the extension's host (the launcher writes them while the switch is on) go with Win.apk.
Root: HKCU; Subkey: "Software\Google\Chrome\NativeMessagingHosts\com.winapk.applinks"; Flags: dontcreatekey uninsdeletekey
Root: HKCU; Subkey: "Software\Microsoft\Edge\NativeMessagingHosts\com.winapk.applinks"; Flags: dontcreatekey uninsdeletekey
; A store ticked on the Tasks page: its switch in Settings > Stores (the launcher's extra_store_setting).
Root: HKCU; Subkey: "Software\Win.apk"; ValueType: dword; ValueName: "StoreOgenPlay"; ValueData: 1; Tasks: storeogenplay

[UninstallDelete]
; The apps' shortcuts the library made (Start > Win.apk Apps).
Type: filesandordirs; Name: "{userprograms}\Win.apk Apps"

[Run]
; The framework's class-data sharing archive for this Win.apk (host/cds.h), made now as Android
; compiles its framework at an update, so that no app start makes it: a second JVM of 200 MB
; beside the app 10 s into its first start doubled that start's memory. Hidden; an install
; without it still works (the first app install starts it in the background, or else the
; first app start makes it).
Filename: "{app}\bin\winapk-runtime.exe"; Parameters: "--cds-prepare"; StatusMsg: "{cm:Optimizing}"; Flags: runhidden
Filename: "{app}\Win.apk.exe"; Description: "{cm:OpenWinApk}"; Flags: nowait postinstall skipifsilent

[UninstallRun]
; The apps' shortcuts the library made, on the desktop and in Start > Win.apk Apps: they start Win.apk.exe --run,
; which is about to go. Found by their target, so the user's own shortcuts stay (launcher_main.cpp,
; remove_shortcuts_main). Runs before the files are removed.
Filename: "{app}\Win.apk.exe"; Parameters: "remove-shortcuts"; Flags: runhidden waituntilterminated; RunOnceId: "RemoveAppShortcuts"
; The background updates' scheduled task earlier builds made (the launcher opens the windows itself now, while
; it runs, and deletes the task once at its start; this removes it should that start never have come).
Filename: "{sys}\schtasks.exe"; Parameters: "/Delete /TN ""Win.apk\Background updates"" /F"; Flags: runhidden; RunOnceId: "DeleteBackgroundUpdatesTask"

[Code]
// Inno Setup's right-to-left forms flip their controls but not the title bar:
// that takes WS_EX_LAYOUTRTL, which the VCL does not set (Setup.SetupForm.pas).
// Set here, with WS_EX_NOINHERITLAYOUT so the controls inside keep drawing
// themselves as they do, it mirrors the frame and the form's own coordinates.
// The form's direct children are then placed mirrored too, so they are flipped
// back first: InitializeWizard runs before Inno Setup flips the controls, and
// two flips leave them where the mirrored form shows them right to left.
// Pascal Script has no Anchors on TControl, so only their positions are
// flipped; the wizard keeps one size (WizardResizable=no), where anchors do
// not move anything.
const
  GWL_EXSTYLE = -20;
  WS_EX_LAYOUTRTL = $00400000;
  WS_EX_NOINHERITLAYOUT = $00100000;
  SWP_NOSIZE = $0001;
  SWP_NOMOVE = $0002;
  SWP_NOZORDER = $0004;
  SWP_FRAMECHANGED = $0020;

function GetWindowLongW(hWnd: HWND; nIndex: Integer): LongInt;
  external 'GetWindowLongW@user32.dll stdcall';
function SetWindowLongW(hWnd: HWND; nIndex: Integer; dwNewLong: LongInt): LongInt;
  external 'SetWindowLongW@user32.dll stdcall';
function SetWindowPos(hWnd: HWND; hWndInsertAfter: HWND; X, Y, cx, cy: Integer; uFlags: UINT): BOOL;
  external 'SetWindowPos@user32.dll stdcall';

procedure MirrorTitleBar(Form: TForm);
var
  I: Integer;
  C: TControl;
begin
  for I := 0 to Form.ControlCount - 1 do begin
    C := Form.Controls[I];
    C.Left := Form.ClientWidth - C.Left - C.Width;
  end;
  SetWindowLongW(Form.Handle, GWL_EXSTYLE,
    GetWindowLongW(Form.Handle, GWL_EXSTYLE) or WS_EX_LAYOUTRTL or WS_EX_NOINHERITLAYOUT);
  SetWindowPos(Form.Handle, 0, 0, 0, 0, 0, SWP_NOMOVE or SWP_NOSIZE or SWP_NOZORDER or SWP_FRAMECHANGED);
end;

procedure InitializeWizard;
begin
  if ActiveLanguage = 'hebrew' then MirrorTitleBar(WizardForm);
end;

// The app file types Win.apk opens: each is let go only while it still names Win.apk's file type, so a program that
// took one since keeps it, and none is left naming a file type that is removed (WinApk.Package, uninsdeletekey).
procedure ReleaseFileType(const Ext: String);
var
  Key, Value: String;
begin
  Key := 'Software\Classes\' + Ext;
  if RegQueryStringValue(HKCU, Key, '', Value) and (CompareText(Value, 'WinApk.Package') = 0) then begin
    RegDeleteValue(HKCU, Key, '');
    RegDeleteKeyIfEmpty(HKCU, Key);
  end;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usUninstall then begin
    ReleaseFileType('.apk');
    ReleaseFileType('.apkm');
    ReleaseFileType('.xapk');
    ReleaseFileType('.apks');
  end;
end;
