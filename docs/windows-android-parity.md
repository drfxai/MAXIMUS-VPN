# Windows x64 ↔ Android parity — gap list and stages

Plan: port all Android features, design, effects and animations to the Windows desktop app,
EXCEPT the Servers, Panels and AI-agent sections. Version stays V1.0.1.
Branch `windows-android-parity` (from main 58b012c3).

Interpretation used: "Servers" = the Android server-management area (ui/panels/servers/**: install wizard, tunnels,
server detail, SSH tooling) and "Panels" = ui/panels/** (3x-ui/Marzban/BPB/Cloudflare panel manager, Smart Manager,
Premium Psiphon panel, cockpit). The Android "Nodes" tab (ui/servers/ServersScreen = the user's own configs) maps to
the existing Windows "Personal configs" screen and is in scope. AI = ui/ai/** and the AI rows in Home/Settings.

## Inventory (Android screen → Windows status)

| Android (app/src/main/java/com/example/ui/…) | What it is | Windows before | Stage |
|---|---|---|---|
| home/HomeScreen + EarthGlobe/EarthHero | Globe hero, power button, Smart button, active card, method picker | Done (shared EarthGlobe, ported cards) | — |
| components/ThemeToggleSwitch | Sun/moon theme switch in Home top bar (spring thumb, rotating icon, drag) | Missing | **1 (done)** |
| theme/* light palette | Light theme (LightAppColors, light scheme) | Dark only | **1 (done)** |
| settings/SettingsHub + SettingsComponents | Hub header (logo, version, update chip), Network featured cards, Protection, App & tools, About | Flat single page | **1 (done)** |
| settings/SettingsPages + SettingsScreen transition | One page per entry, 260 ms slide + fade, mirrored in RTL | Missing | **1 (done)**: Connection, Routing & DNS (→ Routing screen), Sharing, Privacy, Anti-censorship, Appearance, App updates, Engine updates, Diagnostics, About; plus a Windows page |
| popups/BrandIcons | Telegram / YouTube / GitHub logos | Missing | **1 (done, shared source)** |
| diagnostics/DiagnosticsScreen | Logs / telemetry | Done in #325 | — |
| home/LandingTourDialog, LandingPromoSection | Architecture tour dialog, promo showcase cards | Missing | **2 (done: tour; the promo section is unused on Android and not ported)** |
| language/LanguagePickerScreen | First-launch language picker (cards follow highlight) | Missing (fa default, switch in Settings) | **2 (done)** |
| popups/LaunchPopups + PopupContent | Launch "join community" and "update available" pop-ups (gold/violet brand look) | Missing | **2 (done)** |
| popups/VerifiedUpdateDialog | Verified update sheet with real progress | Inline row in Settings | **2 (done, shared UpdateProgressModel)** |
| home/SmartConnectSheet | Smart Connect search sheet (stages, totals, badges) | Attempts card only | **2 (done)** |
| home/LeakProtectionCard | Leak-protection suggestion | n/a on Windows (TUN captures all; kill switch exists) | skip / doc |
| home/UnlockMode | DNS "unlock" mode (service orbit, DNS servers, health) | Missing | 3 (needs a Windows DNS-only mode in core) |
| top10/Top10Screen | Top 10 ranking of configs | Missing | **2 (done, from Benchmark results; 4 of 6 categories)** |
| benchmark/BenchmarkScreen | Benchmark of configs (latency/throughput) | Partial (Test / Test all, quality Smart order) | **2 (done)** |
| importing/ImportScreen | Import (clipboard, file, QR, text) | Partial (paste, file) | **2 (done, QR from image file)** |
| subscription/SubscriptionsScreen | Subscriptions overview (colour bar, per-sub cards) | Partial (list in Personal configs) | **2 (done; free-source hub and presets not ported)** |
| addserver/AddServerScreen, servers/EditConfigScreen | Manual add + full field editor | Partial (JSON edit dialog) | 3 |
| share/ShareOfflineSheet, ScanShareScreen | Share a config as link/code/QR; scan from phone | Missing | 3 |
| freeconfigs/FreeConfigs* | Free configs list + verified refresh | Partly covered by Config finder | 3 |
| protocols/Protocols* | Protocol tester tiles | Missing | 3 |
| vip/VipContent | VIP section (gold palette) | Missing | 3 |
| lab/* (NetworkLab, BuiltinConnection, LabChain, ShadowLink, Revive, TransportTools) | LAB workspaces | Chains done (#324); rest missing | 3 |
| analytics/ConnectionAnalytics | Firewall type, connection analytics | Missing | 3 |
| ghost/GhostRiderDashboard | Privacy dashboard | Missing | 3 |
| browser/GodBrowserScreen | Hardened in-app browser (WebView) | Missing | 3 (needs an embedded browser on Windows; may not be feasible) |
| chat/SecretChatScreen | Secret chat | Missing | 3 |
| connections/ShirokhorshidSettingsDialog | Shir o Khorshid settings | Done (Anti-censorship page) | — |
| panels/**, panels/servers/** | Panels, servers | — | excluded by user |
| ai/** | AI agent | — | excluded by user |

## Stage 1 — done in #326 (design system, Settings, light theme, theme switch)

- Ported the Android Settings design system (desktop/.../ui/SettingsKit.kt: groups, rows, chips, choice rows,
  status chip, Advanced expander, top bar with mirrored back arrow) with the same sizes, colours and animations.
- Settings hub + pages (desktop/.../ui/SettingsScreen.kt) with Android's page transition (slideIn 1/5 + fade 220,
  slideOut 1/8 + fade 160, 260 ms, mirrored in RTL); hub summaries mirror SettingsLabels.hubText from Windows settings.
- Light theme (DesktopSettings.darkTheme, default dark; MaximusTheme passes it to the shared MyApplicationTheme);
  hard-coded dark colours made theme-aware (message bar, failure card, Smart button, picker accent) using Android's
  light values.
- Home: Android ThemeToggleSwitch (desktop/.../ui/ThemeToggle.kt) at the top end.
- Reset all settings (keeps personal configs, language, theme, current pick), update-check "Checking…" state,
  engine inventory, About & community with the shared Android BrandIcons.
- Strings: ~60 more Android keys through the desktop string generator; desktop-only texts in S (fa + en).
- Icons: scripts/windows/icons.py now supports auto-mirrored icons; 21 more icons generated.
- Mono text fields are LTR in the Persian layout (IP lists no longer reorder).
- Previews: `./gradlew -p desktop renderPreviews` writes build/previews/v13-*.png (fa/en, dark/light).
- Tests: desktop 30 (new ParityDesktopTest 5), core 108 (unchanged).

## Stage 2 — done (onboarding, launch pop-ups, update sheet, Smart Connect sheet, config tools)

- First launch: the Android LanguagePickerScreen (desktop/.../ui/Onboarding.kt) before anything else; texts and layout
  direction follow the highlighted card; same wash, glowing emblem (the Android img_maximus_emblem), card scale/border
  animations. Settings files written before this version count as already chosen (DesktopSettings.parse).
- Landing tour (Android LandingTourDialog, unused on Android itself): once after the language choice, and from
  Settings > About > Architecture & security model. Every pillar describes what the Windows build really does.
- Launch sequence (Android LaunchPopups order, one overlay at a time): tour → quick-start wizard → "join the community"
  (Don't show again) → "new update available" (Later hides that version for 24 h, UpdateCheck.shouldPopup) → the
  verified update sheet (Android VerifiedUpdateDialog) driven by the shared Android UpdateProgressModel (now compiled
  into core): real download bytes, SHA-256 + size check, then "Install now" starts the installer. Settings > App updates
  opens the same sheet. Windows wording: SHA-256 + size (no publisher signature; the app is not code-signed).
- Modal layer (ui/Overlay.kt): scrim, Esc/click to close, dialog scale-in from 92 %, bottom-sheet slide-up.
- Smart Connect sheet (Android SmartConnectSheet + LAB palette, ui/SmartConnectSheet.kt + LabKit.kt) and its Home
  entry: stages from the helper's real plan and attempts (HelperStatus.smart/plan, core SmartSearch), totals, meter,
  Stop; connected view with test path, exit IP, country, latency and "how it was found". Manual picks keep the
  attempts list.
- Config tools (ui/ConfigTools.kt), opened from Personal configs' hub chips like Android's Nodes hub; Top 10 is also in
  the sidebar (Android bottom bar item): Top 10 (Overall, Fastest, Lowest ping, Most stable; Android's packet-loss and
  gaming categories are left out because Windows cannot measure them), Benchmark lab (Quick / Balanced / Deep real-path
  runs through each config's own tunnel, untested-only, est. data, retry failed, pause/resume/cancel, live feed; results
  kept in benchmark.json; core bench/Benchmark.kt), Universal import (paste, file, QR code image via ZXing 3.5.3, with
  the Android analysis summary before import), Subscriptions overview (share bar, per-subscription cards, update all,
  add with name, delete confirm). Android's free-source hub and presets are not ported.
- Home: the public-IP card shows place and network on separate lines (network name up to two lines, ASN as a chip),
  so the network name is no longer cut to a few letters.
- Strings: ~60 more Android keys through the generator; Windows texts in S (fa + en), «ماکسیموس VPN» in Persian.
- Icons: 20 more generated by scripts/windows/icons.py.
- Previews: build/previews/v14-*.png (48: fa/en, dark/light). Tests: core 118 (+10 ParityStage2Test), desktop 35
  (+5 ParityStage2DesktopTest).

## Stage 3 — later
UnlockMode (DNS), Add/Edit config editor, Share/Scan, Free configs, Protocols, VIP, LAB workspaces, Connection analytics,
Ghost Rider dashboard, Secret chat, GOD browser (feasibility check first).
