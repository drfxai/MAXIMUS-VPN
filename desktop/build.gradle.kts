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
/** MSI needs MAJOR.MINOR.BUILD with no suffix. */
val msiVersion = desktopVersion.substringBefore('-')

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
sourceSets { main { kotlin.srcDir(generateBuildInfo) } }

compose.desktop {
  application {
    mainClass = "com.drfxai.maximus.desktop.MainKt"
    jvmArgs += listOf("-Dfile.encoding=UTF-8", "-Xmx512m")
    nativeDistributions {
      targetFormats(TargetFormat.Msi)
      packageName = "MAXIMUS VPN"
      packageVersion = msiVersion
      description = "MAXIMUS VPN for Windows (alpha)"
      vendor = "drfxai"
      copyright = "AGPL-3.0"
      licenseFile.set(project.file("../LICENSE"))
      // resources/windows/ holds the engines (radiance.exe, psiphon.exe, sing-box.exe, wintun.dll), filled by CI.
      appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
      includeAllModules = true
      windows {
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
