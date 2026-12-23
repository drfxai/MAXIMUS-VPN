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
  // Stage 3: LAB service check and captive-portal judge, Secret chat's Atomic ID and AES-GCM helpers.
  "com/example/vpn/lab/ServiceCheck.kt",
  "com/example/vpn/shadowlink/CaptivePortalProbe.kt",
  "com/example/chat/CryptoE2ee.kt",
  // Phase 3: the TCP-only personal-server profile check (VLESS REALITY, VLESS/Trojan over WS or gRPC with TLS).
  "com/example/vpn/personal/PersonalServerProfile.kt",
  // Phase A UX: exit truth (the country a config's name claims vs the exit measured through the tunnel).
  "com/example/vpn/verify/ExitTruth.kt",
  // Subscription links: what a pasted text is, the local-address refusal, the User-Agent and the panel headers.
  "com/example/vpn/subscription/SubscriptionLink.kt",
  // Phase A: one-tap import links (maximus://, hiddify://, v2rayng://, clash://, sing-box://), read by the Windows
  // `maximus:` URL protocol handler too.
  "com/example/vpn/engine/DeepLinkImport.kt",
  // The subscription inside a pasted message or app import link (Nodes > Add on Android, Add subscription on Windows).
  "com/example/vpn/subscription/PastedSubscription.kt",
  // The MASQUE engine's negotiated TLS key exchange (usque's report line; post-quantum badge on Home).
  "com/example/vpn/sidecar/TlsKeyExchange.kt",
  // Aether's MASQUE TLS client profiles (the same wire arguments on Android and Windows).
  "com/example/vpn/sidecar/AetherTlsProfiles.kt",
  // Smart Connect's data check (throughput verdict, stall watchdog) and how the network blocks (MahsaNet #692 patterns,
  // Iranian ISP by address range) with the engine order that follows from it.
  "com/example/vpn/smart/ThroughputVerdict.kt",
  "com/example/vpn/smart/ThroughputBook.kt",
  "com/example/vpn/smart/BlockSignature.kt",
  "com/example/vpn/smart/BlockAwareOrder.kt",
)
val sharedAndroidTests = listOf(
  "com/example/vpn/connections/CloudflareRangesTest.kt",
  "com/example/vpn/connections/PsiphonFallbackLadderTest.kt",
  "com/example/vpn/lab/ServiceCheckTest.kt",
  "com/example/vpn/personal/PersonalServerProfileTest.kt",
  "com/example/vpn/verify/ExitTruthTest.kt",
  "com/example/vpn/subscription/SubscriptionLinkTest.kt",
  "com/example/vpn/engine/DeepLinkImportTest.kt",
  "com/example/vpn/subscription/PastedSubscriptionTest.kt",
  "com/example/vpn/sidecar/TlsKeyExchangeTest.kt",
  "com/example/vpn/smart/ThroughputVerdictTest.kt",
  "com/example/vpn/smart/BlockSignatureTest.kt",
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

// The Unlock mode server list: the Android asset unlock/dns.txt (one copy), read by core UnlockDnsList.bundled().
val syncSharedResources by tasks.registering(Sync::class) {
  from(androidRoot.resolve("main/assets")) { include("unlock/dns.txt", "iran/operators.txt") }
  into(layout.buildDirectory.dir("generated/shared-android/resources"))
}

sourceSets {
  main { kotlin.srcDir(syncSharedSources); resources.srcDir(syncSharedResources) }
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
