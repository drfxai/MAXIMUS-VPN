; MAXIMUS VPN for Windows: the branded Setup (setup.exe), built by CI with Inno Setup 6.7+ next to the MSI.
; It installs the same app image as the MSI (createDistributable output) and shares nothing else with it.
;   ISCC.exe /DAppVersion=1.0.1 /DAppImageDir=<app image dir> /DOutDir=<dir> maximus.iss
; The app's name: MAXIMUS VPN in English, «ماکسیموس VPN» in Persian (shortcuts, Persian wizard texts below).
; Upgrades: the same AppId replaces any earlier setup.exe install (older or newer version), and an MSI install of the
; app (any version, e.g. the earlier 1.1.x test MSIs) is uninstalled first ([Code], PrepareToInstall).
; This file is UTF-8 with a BOM (Persian text).
#ifndef AppVersion
  #error AppVersion is required
#endif
#ifndef NumericVersion
  #define NumericVersion AppVersion
#endif
#ifndef AppImageDir
  #error AppImageDir is required
#endif
#ifndef OutDir
  #define OutDir "."
#endif
#define AppName "MAXIMUS VPN"
#define AppNameFa "ماکسیموس VPN"
#define AppExe "MAXIMUS VPN.exe"
#define AppPublisher "DrFXAi"
#define AppUrl "https://github.com/drfxai/MAXIMUS-VPN"

[Setup]
; Stable: a later setup.exe upgrades this install in place. (The MSI has its own upgrade code.)
AppId={{3B6C2F4E-8A1D-4C57-9E2B-6D0F4A7C1E93}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} V{#AppVersion}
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
OutputBaseFilename=MAXIMUS-VPN-V{#AppVersion}-Windows-x64-Setup
Compression=lzma2/max
SolidCompression=yes
CloseApplications=yes
ShowLanguageDialog=yes
; Show the Welcome page (off by default in Inno 6) so the app name greets the user.
DisableWelcomePage=no
; Maximus look: forced dark style and the brand space backdrop on every page. The Welcome/Finished emblem and the
; small top-right emblem are TRANSPARENT PNGs drawn straight onto that backdrop (back colour none), so there is no panel
; or seam; the wordmark is set as type (Cinzel, OFL). Sizes follow Inno 6.6+'s DPI tables (scripts/windows/make-brand.py).
WizardStyle=modern dark includetitlebar
WizardBackColor=#090A0F
WizardBackImageFile=back-596.png,back-796.png,back-994.png,back-1193.png,back-1272.png,back-1471.png,back-1630.png
WizardImageFile=wizard-202.png,wizard-269.png,wizard-336.png,wizard-403.png,wizard-430.png,wizard-498.png,wizard-534.png
WizardImageBackColor=none
WizardSmallImageFile=small-58.png,small-77.png,small-97.png,small-116.png,small-124.png,small-143.png,small-159.png
WizardSmallImageBackColor=none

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
fa.LaunchApp=اجرای {#AppNameFa}
en.ShortcutName={#AppName}
fa.ShortcutName={#AppNameFa}
en.RemoveOldFailed=The earlier MAXIMUS VPN install (MSI) could not be removed (error %1). Remove it in Settings > Apps, then run Setup again.
fa.RemoveOldFailed=نصب قبلی {#AppNameFa} (MSI) حذف نشد (خطای %1). آن را از تنظیمات ویندوز > برنامه‌ها حذف کنید و دوباره نصب را اجرا کنید.

[Messages]
; Persian wizard texts with the Persian app name (Farsi.isl's own lines with [name] / %1 filled in).
fa.SetupWindowTitle=نصب کننده - {#AppNameFa} V{#AppVersion}
fa.UninstallAppFullTitle=حذف کننده {#AppNameFa}
fa.WelcomeLabel1=به ویزارد نصب کننده {#AppNameFa} خوش آمدید
fa.WelcomeLabel2=این برنامه {#AppNameFa} V{#AppVersion} را بر روی کامپیوتر شما نصب می‌کند.‏%n%nپیشنهاد می‌شود قبل از ادامه تمامی اپلیکیشن های دیگر را ببندید.‏
fa.SelectDirDesc=کجا باید {#AppNameFa} نصب شود؟
fa.SelectDirLabel3=نصب کننده {#AppNameFa} را در پوشه زیر نصب می‌کند.‏
fa.SelectTasksLabel2=وظایف اضافی را که تمایل دارید در هنگام نصب {#AppNameFa} انجام داده شود را انتخاب کرده، سپس بر روی بعدی کلیک کنید.‏
fa.ReadyLabel1=نصب کننده آماده شروع نصب {#AppNameFa} بر روی کامپیوتر شماست.‏
fa.PreparingDesc=نصب کننده در حال آماده سازی برای نصب {#AppNameFa} بر روی کامپیوتر شماست.
fa.InstallingLabel=لطفاً تا زمانی که نصب کننده {#AppNameFa} را بر روی کامپیوتر شما نصب می‌کند، صبر کنید.
fa.FinishedHeadingLabel=در حال تکمیل ویزارد نصب کننده {#AppNameFa}
fa.FinishedLabelNoIcons=نصب کننده، عملیات نصب {#AppNameFa} بر روی کامپیوتر شما را به پایان رساند.
fa.FinishedLabel=نصب کننده، عملیات نصب {#AppNameFa} بر روی کامپیوتر شما را به پایان رساند. اپلیکیشن می‌تواند با انتخاب میانبر های نصب شده اجرا شود.

[Tasks]
Name: "desktopicon"; Description: "{cm:DesktopIconTask}"; Flags: checkedonce

[Files]
Source: "{#AppImageDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\{cm:ShortcutName}"; Filename: "{app}\{#AppExe}"; IconFilename: "{app}\{#AppExe}"
Name: "{autodesktop}\{cm:ShortcutName}"; Filename: "{app}\{#AppExe}"; IconFilename: "{app}\{#AppExe}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AppExe}"; Description: "{cm:LaunchApp}"; Flags: nowait postinstall skipifsilent runasoriginaluser

[UninstallRun]
; The elevated helper and its sign-in task (Settings) belong to this install; stop them before files go.
Filename: "{sys}\schtasks.exe"; Parameters: "/Delete /TN ""MAXIMUS VPN Helper"" /F"; Flags: runhidden; RunOnceId: "RemoveHelperTask"
Filename: "{sys}\taskkill.exe"; Parameters: "/F /T /IM ""{#AppExe}"""; Flags: runhidden; RunOnceId: "StopApp"

[Code]
const
  UninstallRoot = 'SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall';

{ An MSI install of this app (any version; earlier MSIs named the publisher "drfxai"), from the uninstall entries
  Windows Installer writes: the key is the product code. }
function IsMaximusMsi(const Key: String): Boolean;
var
  IsMsi: Cardinal;
  Name, Publisher: String;
begin
  Result := RegQueryDWordValue(HKLM64, UninstallRoot + '\' + Key, 'WindowsInstaller', IsMsi) and (IsMsi = 1) and
    RegQueryStringValue(HKLM64, UninstallRoot + '\' + Key, 'DisplayName', Name) and (Name = '{#AppName}') and
    RegQueryStringValue(HKLM64, UninstallRoot + '\' + Key, 'Publisher', Publisher) and (CompareText(Publisher, '{#AppPublisher}') = 0);
end;

{ Replace an earlier MSI install: stop the app and its helper, then uninstall the MSI quietly before files are copied. }
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  Keys: TArrayOfString;
  I, Code: Integer;
begin
  Result := '';
  if not RegGetSubkeyNames(HKLM64, UninstallRoot, Keys) then exit;
  for I := 0 to GetArrayLength(Keys) - 1 do
    if IsMaximusMsi(Keys[I]) then
    begin
      Exec(ExpandConstant('{sys}\taskkill.exe'), '/F /T /IM "{#AppExe}"', '', SW_HIDE, ewWaitUntilTerminated, Code);
      Exec(ExpandConstant('{sys}\schtasks.exe'), '/Delete /TN "MAXIMUS VPN Helper" /F', '', SW_HIDE, ewWaitUntilTerminated, Code);
      Log('Removing the earlier MSI install ' + Keys[I]);
      if not Exec(ExpandConstant('{sys}\msiexec.exe'), '/x ' + Keys[I] + ' /qn /norestart', '', SW_HIDE, ewWaitUntilTerminated, Code) then
        Code := -1;
      Log('msiexec /x exit code ' + IntToStr(Code));
      if Code = 3010 then
        NeedsRestart := True
      else if (Code <> 0) and (Code <> 1605) then
      begin
        Result := FmtMessage(CustomMessage('RemoveOldFailed'), [IntToStr(Code)]);
        exit;
      end;
    end;
end;
