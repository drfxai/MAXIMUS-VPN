import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  kotlin("jvm") version "2.4.21"
  kotlin("plugin.serialization") version "2.4.21"
}

group = "com.drfxai.maximus"
version = rootDir.resolve("../desktop/version.txt").readText().trim()

// Pure (no android.*, no org.json) files of the Android app, compiled here from their one copy in app/ so the
// desktop build shares them without forking. Their Android unit tests run here too. Add a file only when it has
// no Android dependency; the Android build keeps compiling the same files itself.
val sharedAndroidSources = listOf(
  "com/example/core/SecretRedactor.kt",
  "com/example/vpn/ManualEnginePick.kt",
  "com/example/vpn/connections/CloudflareRanges.kt",
  "com/example/vpn/connections/PsiphonFallbackLadder.kt",
  // The update sheet's phase/step/progress model (only real updater status; no invented speed or step).
  "com/example/update/UpdateProgressModel.kt",
)
val sharedAndroidTests = listOf(
  "com/example/vpn/connections/CloudflareRangesTest.kt",
  "com/example/vpn/connections/PsiphonFallbackLadderTest.kt",
)
val androidRoot = rootDir.resolve("../app/src")

val syncSharedSources by tasks.registering(Sync::class) {
  from(androidRoot.resolve("main/java")) { include(sharedAndroidSources) }
  into(layout.buildDirectory.dir("generated/shared-android/main"))
}
val syncSharedTests by tasks.registering(Sync::class) {
  from(androidRoot.resolve("test/java")) { include(sharedAndroidTests) }
  into(layout.buildDirectory.dir("generated/shared-android/test"))
}

sourceSets {
  main { kotlin.srcDir(syncSharedSources) }
  test { kotlin.srcDir(syncSharedTests) }
}

kotlin {
  compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}
java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
  api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
  testImplementation("junit:junit:4.13.2")
  testImplementation(kotlin("test-junit"))
}

tasks.test {
  // Generated sing-box configs for `sing-box check` in CI (see .github/workflows/windows-desktop.yml).
  systemProperty("maximus.singboxFixtures", layout.buildDirectory.dir("singbox-fixtures").get().asFile.absolutePath)
  testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
