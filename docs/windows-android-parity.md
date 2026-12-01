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
| home/LandingTourDialog, LandingPromoSection | Architecture tour dialog, promo showcase cards | Missing | 2 |
| language/LanguagePickerScreen | First-launch language picker (cards follow highlight) | Missing (fa default, switch in Settings) | 2 |
| popups/LaunchPopups + PopupContent | Launch "join community" and "update available" pop-ups (gold/violet brand look) | Missing | 2 |
| popups/VerifiedUpdateDialog | Verified update sheet with real progress | Inline row in Settings | 2 |
| home/SmartConnectSheet | Smart Connect search sheet (stages, totals, badges) | Attempts card only | 2 |
| home/LeakProtectionCard | Leak-protection suggestion | n/a on Windows (TUN captures all; kill switch exists) | skip / doc |
| home/UnlockMode | DNS "unlock" mode (service orbit, DNS servers, health) | Missing | 3 (needs a Windows DNS-only mode in core) |
| top10/Top10Screen | Top 10 ranking of configs | Missing | 2 (ranking from NodeTester results) |
| benchmark/BenchmarkScreen | Benchmark of configs (latency/throughput) | Partial (Test / Test all, quality Smart order) | 2 |
| importing/ImportScreen | Import (clipboard, file, QR, text) | Partial (paste, file) | 2 (QR from image file) |
| subscription/SubscriptionsScreen | Subscriptions overview (colour bar, per-sub cards) | Partial (list in Personal configs) | 2 |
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

## Stage 1 — this PR (design system, Settings, light theme, theme switch)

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

## Stage 2 — next PR (onboarding + config tools)
LandingTourDialog, LanguagePickerScreen (first launch), LaunchPopups (community/update), VerifiedUpdateDialog,
SmartConnectSheet, Top10, Benchmark screen, Subscriptions overview, Import (QR from image).

## Stage 3 — later
UnlockMode (DNS), Add/Edit config editor, Share/Scan, Free configs, Protocols, VIP, LAB workspaces, Connection analytics,
Ghost Rider dashboard, Secret chat, GOD browser (feasibility check first).
