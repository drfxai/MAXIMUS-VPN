import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  kotlin("jvm") version "2.4.21"
  kotlin("plugin.serialization") version "2.4.21"
  id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
  id("org.jetbrains.compose") version "1.12.2"
}

/** The user-facing desktop version, e.g. 1.1.0-alpha1 (desktop/version.txt). */
val desktopVersion = file("version.txt").readText().trim()
/**
 * MSI needs MAJOR.MINOR.BUILD, and only a higher one upgrades in place, so the pre-release goes into BUILD:
 * X.Y.Z-alphaN -> X.Y.(100Z+N), -betaN -> X.Y.(100Z+50+N), X.Y.Z -> X.Y.(100Z+99). 1.1.0-alpha2 is 1.1.2, above
 * 1.1.0-alpha1's 1.1.0. (.github/workflows/windows-desktop.yml computes the same for setup.exe.)
 */
val msiVersion = run {
  val m = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-(alpha|beta)(\d+))?$""").matchEntire(desktopVersion)
    ?: throw GradleException("desktop/version.txt must be X.Y.Z, X.Y.Z-alphaN or X.Y.Z-betaN: $desktopVersion")
  val (major, minor, patch, kind, n) = m.destructured
  val build = patch.toInt() * 100 + when (kind) { "alpha" -> n.toInt(); "beta" -> 50 + n.toInt(); else -> 99 }
  "$major.$minor.$build"
}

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
  testImplementation("junit:junit:4.13.2")
  testImplementation(kotlin("test-junit"))
}

// Version and build facts for the About section, generated so they cannot drift from version.txt.
val generateBuildInfo by tasks.registering {
  val out = layout.buildDirectory.dir("generated/buildinfo")
  val v = desktopVersion
  inputs.property("version", v)
  outputs.dir(out)
  doLast {
    val f = out.get().file("com/drfxai/maximus/desktop/BuildInfo.kt").asFile
    f.parentFile.mkdirs()
    f.writeText("package com.drfxai.maximus.desktop\n\nobject BuildInfo {\n    const val VERSION = \"$v\"\n}\n")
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
)
val syncSharedUi by tasks.registering(Sync::class) {
  from(androidMain.resolve("java")) { include(sharedAndroidUi) }
  into(layout.buildDirectory.dir("generated/shared-android-ui/kotlin"))
}
// The globe's land bits and the header artwork, from the Android assets and drawables.
val syncSharedUiResources by tasks.registering(Sync::class) {
  from(androidMain.resolve("assets")) { include("earth_land.bin"); into("android") }
  from(androidMain.resolve("res/drawable")) { include("ic_maximus_logo.jpg"); into("android") }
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
)
val generateAndroidStrings by tasks.registering {
  val out = layout.buildDirectory.dir("generated/android-strings")
  val en = androidMain.resolve("res/values/strings.xml")
  val fa = androidMain.resolve("res/values-fa/strings.xml")
  val keys = sharedAndroidStrings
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

sourceSets {
  main {
    kotlin.srcDir(generateBuildInfo)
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
      "--description", "MAXIMUS VPN for Windows (alpha)", "--copyright", "AGPL-3.0",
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
      description = "MAXIMUS VPN for Windows (alpha)"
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
