# Windows packaging and brand assets

Everything here is made from the Android app's own artwork, so the two apps look the same:

| File | Made by | From |
| --- | --- | --- |
| `maximus.ico` (16-256 px) | `scripts/windows/make-brand.py` | `app/src/main/res/drawable-nodpi/img_maximus_emblem.webp` (the round emblem, transparent outside the ring) |
| `wix/dialog.bmp` (493x312), `wix/banner.bmp` (493x58) | same | emblem + the wordmark set in Cinzel (`scripts/windows/brand-fonts/`, OFL) |
| `inno/back-*.png` (opaque backdrop), `inno/wizard-*.png`, `inno/small-*.png` (transparent, drawn on the backdrop) | same | same; sizes from Inno 6.6+'s DPI tables |
| `../src/main/resources/brand/*.png` | same | emblem (window, taskbar, tray, sidebar mark) |
| `../src/main/resources/fonts/MaximusUI-*.ttf` | `scripts/windows/build-ui-fonts.py` | Inter (`app/src/main/res/font`) + Noto Sans Arabic |
| `../src/main/kotlin/.../ui/icons/MaterialIcons.kt` | `scripts/windows/icons.py` | Material icons the Android app uses |

Two installers install the same app image (use one of them):

- **MSI** (`packageBrandedMsi`): jpackage + WiX 3. `wix/main.wxs` is jpackage's own template with one marked block added
  (brand bitmaps, "Launch MAXIMUS VPN" on the last page); `wix/overrides.wxi.template` adds the About/Help/Update
  links. `desktop/build.gradle.kts` (task `packageBrandedMsi`) runs jpackage on the app image with them as `--resource-dir`. Upgrade code
  `6f3a8f0e-4d2b-4b7e-9d61-2a5c3e9b7a41` is fixed, and `main.wxs`'s upgrade table removes any other version with it,
  older or newer, so V1.0.1 (ProductVersion 1.0.1) replaces the earlier 1.1.x test MSIs; CI checks the ProductVersion
  and the upgrade rows, and installs the published build of the same version then the new one on the runner (same version: a new product
  code per build and `IncludeMaximum` in the upgrade row make it a replace, not a repair).
- **Setup** (`inno/maximus.iss`, Inno Setup 6.7): forced dark style with the brand background, English and Persian
  (right-to-left), license page, install folder, desktop shortcut option, "Launch MAXIMUS VPN" at the end, and an
  uninstaller that also removes the helper's sign-in task. AppId `{3B6C2F4E-8A1D-4C57-9E2B-6D0F4A7C1E93}` is fixed, and
  Setup first uninstalls an MSI install of the app (any version). Persian texts and shortcuts use «ماکسیموس VPN».

CI (`.github/workflows/windows-desktop.yml`) checks the MSI's tables for the bitmaps, icon, launch box and upgrade
code, builds setup.exe, renders the UI previews (`./gradlew -p desktop renderPreviews`) and, best effort, screenshots
the installers and the app on the runner's desktop (artifacts `desktop-ui-previews`, `windows-screenshots`).
