// MAXIMUS VPN shared core: Android-independent connection logic (link parsing, subscriptions, sing-box config
// generation, engine selection, traffic verification, failure reasons, helper IPC). A standalone Gradle build so the
// Android build (root settings.gradle.kts) is unchanged; the desktop build includes it with includeBuild("../core").
pluginManagement {
  repositories {
    mavenCentral()
    gradlePluginPortal()
  }
}

dependencyResolutionManagement {
  repositories { mavenCentral() }
}

rootProject.name = "maximus-core"
