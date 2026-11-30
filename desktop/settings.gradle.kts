// MAXIMUS VPN for Windows 11 x64 (alpha). A standalone Gradle build, kept out of the Android build
// (root settings.gradle.kts) so the Android app, its CI and its release workflow are unaffected.
//   ./gradlew -p desktop test packageMsi createDistributable
pluginManagement {
  repositories {
    gradlePluginPortal()
    mavenCentral()
    google()
  }
}

dependencyResolutionManagement {
  repositories {
    mavenCentral()
    google()
  }
}

rootProject.name = "maximus-desktop"

// The shared core (link parsing, sing-box configs, engine selection, verification, IPC).
includeBuild("../core")
