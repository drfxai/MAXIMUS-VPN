; MAXIMUS VPN for Windows: the branded Setup (setup.exe), built by CI with Inno Setup 6.7+ next to the MSI.
; It installs the same app image as the MSI (createDistributable output) and shares nothing else with it.
;   ISCC.exe /DAppVersion=1.1.0-alpha2 /DNumericVersion=1.1.0 /DAppImageDir=<app image dir> /DOutDir=<dir> maximus.iss
#ifndef AppVersion
  #error AppVersion is required
#endif
#ifndef NumericVersion
  #error NumericVersion is required
#endif
#ifndef AppImageDir
  #error AppImageDir is required
#endif
#ifndef OutDir
  #define OutDir "."
#endif
#define AppName "MAXIMUS VPN"
#define AppExe "MAXIMUS VPN.exe"
#define AppPublisher "DrFXAi"
#define AppUrl "https://github.com/drfxai/MAXIMUS-VPN"

[Setup]
; Stable: a later setup.exe upgrades this install in place. (The MSI has its own upgrade code.)
AppId={{3B6C2F4E-8A1D-4C57-9E2B-6D0F4A7C1E93}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher={#AppPublisher}
AppPublisherURL={#AppUrl}
AppSupportURL={#AppUrl}/issues
AppUpdatesURL={#AppUrl}/releases
AppCopyright=AGPL-3.0
VersionInfoVersion={#NumericVersion}
VersionInfoProductName={#AppName}
VersionInfoDescription={#AppName} Setup
DefaultDirName={autopf}\{#AppName}
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
PrivilegesRequired=admin
ArchitecturesAllowed=x64os
ArchitecturesInstallIn64BitMode=x64os
MinVersion=10.0.17763
LicenseFile=..\..\..\LICENSE
SetupIconFile=..\maximus.ico
UninstallDisplayIcon={app}\{#AppExe}
UninstallDisplayName={#AppName}
OutputDir={#OutDir}
OutputBaseFilename=MAXIMUS-VPN-{#AppVersion}-windows-x64-setup
Compression=lzma2/max
SolidCompression=yes
CloseApplications=yes
ShowLanguageDialog=yes
; Maximus look: forced dark style, the brand space backdrop on every page, the emblem panel on Welcome/Finished
; and the emblem top-right on inner pages (images from scripts/windows/make-brand.py).
WizardStyle=modern dark includetitlebar
WizardBackColor=#090A0F
WizardBackImageFile=back-596.png,back-994.png,back-1272.png
WizardImageFile=wizard-100.png,wizard-150.png,wizard-200.png,wizard-250.png
WizardImageBackColor=#090A0F
WizardSmallImageFile=small-100.png,small-150.png,small-200.png,small-250.png
WizardSmallImageBackColor=#090A0F

[Languages]
Name: "en"; MessagesFile: "compiler:Default.isl"
; Unofficial Farsi translation from jrsoftware/issrc tag is-6_7_1 (Files/Languages/Unofficial/Farsi.isl).
Name: "fa"; MessagesFile: "Farsi.isl"

[LangOptions]
fa.LanguageName=فارسی

[CustomMessages]
en.DesktopIconTask=Create a desktop shortcut
fa.DesktopIconTask=ایجاد میان‌بر روی دسکتاپ
en.LaunchApp=Launch MAXIMUS VPN
fa.LaunchApp=اجرای مکسیموس وی‌پی‌ان

[Tasks]
Name: "desktopicon"; Description: "{cm:DesktopIconTask}"; Flags: checkedonce

[Files]
Source: "{#AppImageDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#AppExe}"; IconFilename: "{app}\{#AppExe}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExe}"; IconFilename: "{app}\{#AppExe}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AppExe}"; Description: "{cm:LaunchApp}"; Flags: nowait postinstall skipifsilent runasoriginaluser

[UninstallRun]
; The elevated helper and its sign-in task (Settings) belong to this install; stop them before files go.
Filename: "{sys}\schtasks.exe"; Parameters: "/Delete /TN ""MAXIMUS VPN Helper"" /F"; Flags: runhidden; RunOnceId: "RemoveHelperTask"
Filename: "{sys}\taskkill.exe"; Parameters: "/F /T /IM ""{#AppExe}"""; Flags: runhidden; RunOnceId: "StopApp"
