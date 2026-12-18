import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  kotlin("jvm") version "2.4.21"
  kotlin("plugin.serialization") version "2.4.21"
  id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
  id("org.jetbrains.compose") version "1.12.2"
}

/** The desktop version, X.Y.Z (desktop/version.txt); shown as "V" + version (V1.0.1). The MSI and setup.exe use it as is. */
val desktopVersion = file("version.txt").readText().trim().also {
  if (!Regex("""^\d+\.\d+\.\d+$""").matches(it)) throw GradleException("desktop/version.txt must be X.Y.Z: $it")
}
/**
 * The MSI's ProductVersion. Earlier test MSIs carried 1.1.x; packaging/wix/main.wxs removes ANY other version with the
 * same upgrade code (higher or lower), so this lower 1.0.1 still replaces them.
 */
val msiVersion = desktopVersion

group = "com.drfxai.maximus"
version = desktopVersion

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
  implementation("com.drfxai.maximus:maximus-core")
  implementation(compose.desktop.currentOs)
  implementation("org.jetbrains.compose.material3:material3:1.9.0")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
  implementation("net.java.dev.jna:jna-platform:5.19.1")
  // QR codes in image files (Personal configs > Import > QR image); the same library and version as the Android app.
  implementation("com.google.zxing:core:3.5.3")
  testImplementation("junit:junit:4.13.2")
  testImplementation(kotlin("test-junit"))
}

// Version and build facts for the About section, generated so they cannot drift from version.txt.
val generateBuildInfo by tasks.registering {
  val out = layout.buildDirectory.dir("generated/buildinfo")
  val v = desktopVersion
  // The free config list's public key (DER, base64): the public half of the HUB_SIGNING_KEY secret, as in the Android
  // release build. Empty without the secret, and then the free list is refused as unsigned (the Android rule).
  val hubKey = System.getenv("HUB_PUBLIC_KEY").orEmpty().trim()
  require(hubKey.all { it.isLetterOrDigit() || it in "+/=" }) { "HUB_PUBLIC_KEY must be base64" }
  // The Windows build number (windows-desktop.yml's run number; the publish job writes the same number into the signed
  // windows-update.json), so the in-app updater can offer a rebuild of the same version. 0 in local builds: unknown,
  // and such a build is never offered the same version again.
  val buildEnv = System.getenv("MAXIMUS_WINDOWS_BUILD").orEmpty().trim()
  val build = if (buildEnv.isEmpty()) 0 else requireNotNull(buildEnv.toIntOrNull()?.takeIf { it in 1..99_999_999 }) { "MAXIMUS_WINDOWS_BUILD must be a number from 1 to 99999999" }
  inputs.property("version", v)
  inputs.property("hubKey", hubKey)
  inputs.property("build", build)
  outputs.dir(out)
  doLast {
    val f = out.get().file("com/drfxai/maximus/desktop/BuildInfo.kt").asFile
    f.parentFile.mkdirs()
    f.writeText("package com.drfxai.maximus.desktop\n\nobject BuildInfo {\n    const val VERSION = \"$v\"\n    /** As the user sees it: V1.0.1. */\n    const val DISPLAY_VERSION = \"V$v\"\n" +
      "    /** Windows build number (CI run number of windows-desktop.yml); 0 in a local build. */\n    const val BUILD = $build\n" +
      "    /** The free config list's signing key (public half, DER base64); empty in builds without it. */\n    const val HUB_PUBLIC_KEY = \"$hubKey\"\n}\n")
  }
}
// --- Shared with the Android app: one copy, in app/, compiled here as well (the Android build is unchanged) ---
// Pure Compose files (no android.*): the theme tokens and Material colour scheme, the Home globe and its country table.
val androidMain = rootDir.resolve("../app/src/main")
val sharedAndroidUi = listOf(
  "com/example/ui/theme/Color.kt",
  "com/example/ui/theme/Theme.kt",
  "com/example/ui/theme/Type.kt",
  "com/example/ui/home/EarthGlobe.kt",
  "com/example/ui/home/EarthPlaces.kt",
  "com/example/ui/popups/BrandIcons.kt",
)
val syncSharedUi by tasks.registering(Sync::class) {
  from(androidMain.resolve("java")) { include(sharedAndroidUi) }
  into(layout.buildDirectory.dir("generated/shared-android-ui/kotlin"))
}
// The globe's land bits and the header artwork, from the Android assets and drawables.
val syncSharedUiResources by tasks.registering(Sync::class) {
  from(androidMain.resolve("assets")) { include("earth_land.bin"); into("android") }
  from(androidMain.resolve("res/drawable")) { include("ic_maximus_logo.jpg", "img_maximus_emblem.webp"); into("android") }
  into(layout.buildDirectory.dir("generated/shared-android-ui/resources"))
}
// The Android app's own English and Persian strings for the texts both apps show (Home states, buttons, picker).
val sharedAndroidStrings = listOf(
  "ui_not_connected", "ui_connected_2", "ui_finding_a_path", "ui_tap_the_button_to_connect", "ui_tap_the_button_to_stop",
  "home_failed_title", "home_no_traffic_yet", "ui_active_connection_path", "ui_auto_connect", "ui_connecting_2",
  "ui_auto_connect_on", "ui_your_pick_running", "ui_tap_to_stop", "ui_tap_to_disconnect", "ui_disconnect_2", "ui_cancel",
  "ui_disconnecting", "ui_close", "ui_methods", "ui_picker_new", "ui_picker_engine", "ui_picker_relay_networks",
  "ui_picker_relay_networks_hint", "ui_choose_a_built_in_connection", "ui_connect_without_a_config",
  "picker_desc_psiphon", "picker_desc_psiphon_radiance", "picker_desc_radiance", "nav_settings", "nav_tunnel",
  // Logs (the Android DiagnosticsScreen)
  "ui_diagnostics_telemetry", "ui_real_time_engine_logs_error", "ui_test_end_to_end_vpn", "ui_testing_tunneled_internet",
  "ui_test_dns_path_leak_status", "ui_engine_telemetry", "ui_report_error", "ui_export_report", "ui_copy_full_report",
  "ui_core_engine", "ui_tunnel_ip", "ui_active_node", "ui_latency", "ui_privacy_mode", "ui_subsystem_health", "ui_ui_engine",
  "ui_run_audit", "ui_search_logs_traces", "ui_logs_copied_to_clipboard", "ui_no_logs_matching_current_filter",
  "ui_no_log_entries_captured_yet", "ui_full_report_copied_to_clipboard", "ui_report_an_error", "ui_issue_title",
  "ui_description_error_log", "ui_submit_report", "ui_submit_error_details_for_ui", "ui_e_g_handshake_failed_screen",
  "ui_describe_what_happened_or_paste", "ui_error_report_submitted_logged_to", "ui_testing_vpn_dns",
  // Settings hub and pages (the Android SettingsHub, SettingsPages and SettingsComponents) and the Home theme switch
  "ui_settings", "ui_maximus_vpn_v", "ui_network_2", "ui_protection", "ui_app_tools", "ui_connection", "ui_routing_dns",
  "ui_privacy_security", "ui_anti_censorship", "ui_appearance", "ui_app_updates", "ui_engine_updates", "ui_diagnostics",
  "ui_about_community", "ui_sharing", "settings_chip_checking", "settings_chip_update_ready", "settings_chip_retry",
  "settings_chip_up_to_date", "settings_chip_check", "settings_hub_dark", "settings_hub_light", "settings_hub_update_checking",
  "settings_hub_update_available", "settings_hub_update_unavailable", "settings_hub_update_current", "settings_hub_engines",
  "settings_hub_diagnostics", "settings_hub_about", "ui_back", "a11y_selected", "ui_theme", "ui_dark", "ui_easy_on_the_eyes_at",
  "ui_light", "ui_bright_and_high_contrast", "ui_you_can_also_switch_with", "settings_language", "ui_connection_engines",
  "ui_engine_inventory", "ui_included_in_the_app", "ui_unavailable_on_this_device", "ui_checking", "ui_review_app_update",
  "ui_retry_update_check", "ui_check_for_updates", "ui_engine", "ui_live_logs_telemetry", "ui_connection_events_engine_output_and",
  "ui_reset_all_settings", "ui_restore_routing_and_engine_settings", "ui_version", "ui_developer", "ui_engines", "ui_protocols",
  "ui_community", "ui_news_updates_and_community", "ui_tutorials_and_guides", "ui_source_code_issues_and_contributions",
  "ui_kill_switch", "ui_advanced", "a11y_theme_dark_active", "a11y_theme_light_active", "a11y_light_theme", "a11y_dark_theme",
  // Stage 2: language picker, landing tour, launch pop-ups, verified update sheet, Smart Connect sheet, config tools
  "lang_picker_card_caption", "lang_picker_continue", "lang_picker_title", "nav_top10", "ui_architecture_security_model",
  "ui_built_for_the_adversarial_internet", "ui_core_technology_pillars", "ui_eliminates_tls_certificate_fingerprints",
  "ui_comparison_traditional_vs_maximus", "ui_premium_speed", "ui_elite_security", "ui_don_t_show_again", "ui_new_update_available",
  "ui_later", "ui_cancel_download", "ui_github_release", "ui_ready_to_install", "ui_secure_update", "ui_download_size_from_the_official",
  "ui_checking_sha_256", "ui_smart_connect", "ui_tested", "ui_verified", "ui_failed", "ui_stop", "ui_connect_2", "ui_benchmark_engine",
  "ui_benchmark_lab", "ui_benchmark_precision_mode", "ui_test_untested_only", "ui_est_data", "ui_retry_failed", "ui_testing_2",
  "ui_resume", "ui_pause", "ui_live_verification_results", "ui_universal_import", "ui_universal_import_hub",
  "ui_paste_raw_configuration_text", "ui_paste", "ui_analyze_import", "ui_supported_protocol_formats", "ui_import_analysis_summary",
  "ui_subscriptions", "ui_update_all", "ui_add_subscription", "ui_add_subscription_2", "ui_delete", "ui_delete_2", "ui_need_attention",
  "ui_updated_ago", "ui_not_updated_yet", "ui_no_subscriptions_yet", "ui_provider_name_optional", "ui_e_g_my_premium_proxy",
  "ui_subscription_https_url", "ui_add_sync",
)
val generateAndroidStrings by tasks.registering {
  val out = layout.buildDirectory.dir("generated/android-strings")
  val en = androidMain.resolve("res/values/strings.xml")
  val fa = androidMain.resolve("res/values-fa/strings.xml")
  // Stage 3 keys live in a file (one per line), merged with the list above; duplicates are dropped.
  val stage3 = rootDir.resolve("shared-android-strings-stage3.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
  val keys = (sharedAndroidStrings + stage3).distinct()
  inputs.file(rootDir.resolve("shared-android-strings-stage3.txt"))
  inputs.files(en, fa)
  inputs.property("keys", keys)
  outputs.dir(out)
  doLast {
    fun read(f: File): Map<String, String> {
      val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
      val nodes = doc.getElementsByTagName("string")
      return (0 until nodes.length).associate { i ->
        val e = nodes.item(i) as org.w3c.dom.Element
        e.getAttribute("name") to e.textContent
      }
    }
    // Android resource escapes: \uXXXX, \', \", \n, \t, \@, \?
    fun unescape(v: String): String {
      val t = v.trim().removeSurrounding("\"")
      val b = StringBuilder()
      var i = 0
      while (i < t.length) {
        val c = t[i]
        if (c == '\\' && i + 1 < t.length) {
          val n = t[i + 1]
          when (n) {
            'u' -> { b.append(t.substring(i + 2, i + 6).toInt(16).toChar()); i += 6; continue }
            'n' -> b.append('\n')
            't' -> b.append('\t')
            else -> b.append(n)
          }
          i += 2; continue
        }
        b.append(c); i++
      }
      return b.toString()
    }
    fun kt(v: String) = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\$", "\\\$").replace("\n", "\\n") + "\""
    val e = read(en); val f = read(fa)
    val body = keys.joinToString("\n") { k ->
      val ev = e[k] ?: throw GradleException("Android string $k missing in values/strings.xml")
      val fv = f[k] ?: throw GradleException("Android string $k missing in values-fa/strings.xml")
      "    val ${k.uppercase()} = AndroidString(${kt(unescape(ev))}, ${kt(unescape(fv))})"
    }
    val file = out.get().file("com/drfxai/maximus/desktop/ui/AndroidStrings.kt").asFile
    file.parentFile.mkdirs()
    file.writeText("package com.drfxai.maximus.desktop.ui\n\n/** Generated from the Android app's res/values{,-fa}/strings.xml (desktop/build.gradle.kts). */\n" +
      "object AndroidStrings {\n$body\n}\n")
  }
}

// The pinned manifest of the downloadable engines (scripts/windows/engine_manifest.py), built into the app: the CI engine
// job's windows-engines.json via ENGINE_MANIFEST_FILE, or an empty list (nothing downloadable) in a local build.
val generateEngineManifest by tasks.registering {
  val out = layout.buildDirectory.dir("generated/engine-manifest")
  val src = System.getenv("ENGINE_MANIFEST_FILE").orEmpty().trim()
  val text = if (src.isEmpty()) "{\"schema\":\"maximus-windows-engines/1\",\"engines\":[]}\n" else file(src).readText()
  inputs.property("manifest", text)
  outputs.dir(out)
  doLast {
    val f = out.get().file("engines/windows-engines.json").asFile
    f.parentFile.mkdirs()
    f.writeText(text)
  }
}

sourceSets {
  main {
    kotlin.srcDir(generateBuildInfo)
    resources.srcDir(generateEngineManifest)
    kotlin.srcDir(syncSharedUi)
    kotlin.srcDir(generateAndroidStrings)
    resources.srcDir(syncSharedUiResources)
  }
}

// --- Installer branding: jpackage's WiX sources with the Maximus bitmaps and "Launch MAXIMUS VPN" (packaging/wix) ---
val wixResources = layout.buildDirectory.dir("wix-resources")
val prepareWixResources by tasks.registering {
  val src = project.file("packaging/wix")
  inputs.dir(src)
  outputs.dir(wixResources)
  doLast {
    val dir = wixResources.get().asFile.apply { deleteRecursively(); mkdirs() }
    src.resolve("main.wxs").copyTo(dir.resolve("main.wxs"))
    dir.resolve("overrides.wxi").writeText(src.resolve("overrides.wxi.template").readText().replace("@BRAND_DIR@", src.absolutePath))
  }
}
// Compose's packageMsi puts its own (empty) --resource-dir after any extra arguments, and jpackage keeps the last one,
// so the branded MSI is made by running jpackage on the app image directly, with the same options plus ours.
val brandedMsiDir = layout.buildDirectory.dir("compose/binaries/main/msi")
val packageBrandedMsi by tasks.registering(Exec::class) {
  group = "compose desktop"
  description = "Builds the MSI from the createDistributable app image with the Maximus WiX resources (Windows only)."
  dependsOn("createDistributable", prepareWixResources)
  // Compose registers unzipWix (WiX 3.11 into build/wix311) late, on Windows only.
  dependsOn(tasks.matching { it.name == "unzipWix" })
  val appImage = layout.buildDirectory.dir("compose/binaries/main/app/MAXIMUS VPN")
  val wixBin = layout.buildDirectory.dir("wix311")
  val version = msiVersion
  inputs.dir(appImage)
  inputs.dir(wixResources)
  outputs.dir(brandedMsiDir)
  val exe = if (System.getProperty("os.name").startsWith("Windows")) "jpackage.exe" else "jpackage"
  executable = File(System.getProperty("java.home"), "bin/$exe").absolutePath
  doFirst {
    brandedMsiDir.get().asFile.apply { deleteRecursively(); mkdirs() }
    val wix = wixBin.get().asFile
    if (wix.isDirectory) environment("PATH", wix.absolutePath + File.pathSeparator + System.getenv("PATH"))
    args(
      "--type", "msi", "--app-image", appImage.get().asFile.absolutePath, "--dest", brandedMsiDir.get().asFile.absolutePath,
      "--name", "MAXIMUS VPN", "--app-version", version, "--vendor", "DrFXAi",
      "--description", "MAXIMUS VPN for Windows x64", "--copyright", "AGPL-3.0",
      "--license-file", project.file("../LICENSE").absolutePath, "--icon", project.file("packaging/maximus.ico").absolutePath,
      "--resource-dir", wixResources.get().asFile.absolutePath,
      "--win-dir-chooser", "--win-menu", "--win-menu-group", "MAXIMUS VPN", "--win-shortcut",
      // Stable so a later MSI upgrades this one in place (same as compose.desktop below).
      "--win-upgrade-uuid", "6f3a8f0e-4d2b-4b7e-9d61-2a5c3e9b7a41", "--verbose",
    )
  }
}

compose.desktop {
  application {
    mainClass = "com.drfxai.maximus.desktop.MainKt"
    jvmArgs += listOf("-Dfile.encoding=UTF-8", "-Xmx512m")
    nativeDistributions {
      targetFormats(TargetFormat.Msi)
      packageName = "MAXIMUS VPN"
      packageVersion = msiVersion
      description = "MAXIMUS VPN for Windows x64"
      vendor = "DrFXAi"
      copyright = "AGPL-3.0"
      licenseFile.set(project.file("../LICENSE"))
      // resources/windows/ holds the engines (radiance.exe, psiphon.exe, sing-box.exe, wintun.dll), filled by CI.
      appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
      includeAllModules = true
      windows {
        // The Android launcher artwork as a 16-256 px icon (scripts/windows/make-brand.py): exe, shortcuts, ARP.
        iconFile.set(project.file("packaging/maximus.ico"))
        menu = true
        menuGroup = "MAXIMUS VPN"
        shortcut = true
        dirChooser = true
        perUserInstall = false
        // Stable so a later MSI upgrades this one in place.
        upgradeUuid = "6f3a8f0e-4d2b-4b7e-9d61-2a5c3e9b7a41"
        msiPackageVersion = msiVersion
        exePackageVersion = msiVersion
      }
    }
  }
}

tasks.test {
  testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Headless screenshots of every screen (fa/en) for review: ./gradlew -p desktop renderPreviews -> build/previews/
val renderPreviews by tasks.registering(JavaExec::class) {
  group = "verification"
  description = "Renders the desktop UI to PNG files (no window needed)."
  dependsOn(tasks.named("testClasses"))
  classpath = sourceSets["test"].runtimeClasspath
  mainClass.set("com.drfxai.maximus.desktop.PreviewRendererKt")
  val out = layout.buildDirectory.dir("previews")
  args(out.get().asFile.absolutePath)
  jvmArgs("-Djava.awt.headless=true", "-Dfile.encoding=UTF-8")
  outputs.dir(out)
}
