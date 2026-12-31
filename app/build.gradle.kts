import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64


// import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.roborazzi)
  alias(libs.plugins.secrets)
  // alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(37) }

  defaultConfig {
    applicationId = "com.drfxai.maximusvpn"
    minSdk = 24
    targetSdk = 36
    // Keep this monotonic so installs from the pre-public builds can upgrade.
    // Android requires monotonic versionCode; use the actual release workflow build number.
    // 61 remains the local/debug baseline and the floor for older public builds.
    versionCode = maxOf(61, System.getenv("MAXIMUS_RELEASE_BUILD").orEmpty().trim().toIntOrNull() ?: 0)
    versionName = "1.0.8"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    // The free config list's public key (DER, base64), derived in the release workflow from the
    // HUB_SIGNING_KEY secret. Without it the app refuses every list, as unsigned.
    val hubPublicKey = System.getenv("HUB_PUBLIC_KEY").orEmpty().trim()
    require(hubPublicKey.all { it.isLetterOrDigit() || it in "+/=" }) { "HUB_PUBLIC_KEY must be base64" }
    buildConfigField("String", "HUB_PUBLIC_KEY", "\"$hubPublicKey\"")
    // Public half of OFFICIAL_SIGNING_KEY: with it, the official subscription is accepted only when signed.
    // The official key (ECDSA P-256, SPKI DER, base64) is pinned here so every build, including CI builds
    // without the OFFICIAL_PUBLIC_KEY repository variable, verifies the signed /sub and personal VIP lists.
    // It was checked against the live Worker's sub.signed and vip.signed envelopes. The variable, when set,
    // still takes precedence (key rotation). Public key only; the private key lives only in the Worker secret.
    val pinnedOfficialPublicKey =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEeuqu5XdRB6L7PdqIJ1s9OWQOUJsRdptVAk9vtYm0fw8VtYiplZ6cqui7McsIaiBBzw3yK6Z7pY7DxMsK29Hbow=="
    val officialPublicKey = System.getenv("OFFICIAL_PUBLIC_KEY").orEmpty().trim().ifEmpty { pinnedOfficialPublicKey }
    require(officialPublicKey.all { it.isLetterOrDigit() || it in "+/=" }) { "OFFICIAL_PUBLIC_KEY must be base64" }
    buildConfigField("String", "OFFICIAL_PUBLIC_KEY", "\"$officialPublicKey\"")
    // Independent copies of the official subscription (comma-separated base addresses, see docs/SUBSCRIPTIONS.md).
    val officialMirrors = System.getenv("OFFICIAL_MIRRORS").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
    require(officialMirrors.all { it.matches(Regex("https://[A-Za-z0-9.-]+(:[0-9]+)?(/[A-Za-z0-9._~/-]*)?")) }) { "OFFICIAL_MIRRORS must be https base addresses" }
    buildConfigField("String", "OFFICIAL_MIRRORS", "\"${officialMirrors.joinToString(",")}\"")
    // VIP first-install bootstrap tunnel (com.example.vpn.subscription.VipBootstrap): a share link for a separate,
    // rate/volume-limited user, used only to fetch the VIP list when every VIP address fails. Never committed (public
    // repo): the release workflow passes the VIP_BOOTSTRAP_CONFIG secret; a Gradle property of the same name works for
    // local builds. Empty switches the bootstrap path off. Stored base64-encoded so any link survives as a Java string.
    // A value that is not one share link is dropped with a warning (the build never fails over it; the value is not printed).
    val vipBootstrapRaw = (System.getenv("VIP_BOOTSTRAP_CONFIG") ?: (project.findProperty("VIP_BOOTSTRAP_CONFIG") as String?)).orEmpty().trim()
    val vipBootstrapConfig = vipBootstrapRaw.takeIf { it.contains("://") && !it.contains('\n') }.orEmpty()
    if (vipBootstrapRaw.isNotEmpty() && vipBootstrapConfig.isEmpty()) {
      logger.warn("VIP_BOOTSTRAP_CONFIG is not a single share link; the VIP bootstrap stays off in this build")
    }
    buildConfigField("String", "VIP_BOOTSTRAP_CONFIG",
      "\"${Base64.getEncoder().encodeToString(vipBootstrapConfig.toByteArray(Charsets.UTF_8))}\"")
    // Where the VIP help state sends users for an activation code or subscription link (the bot's t.me link).
    // Empty: the project's Telegram (https://t.me/DrFXAi).
    val vipTelegramUrl = (System.getenv("VIP_TELEGRAM_URL") ?: (project.findProperty("VIP_TELEGRAM_URL") as String?)).orEmpty().trim()
    require(vipTelegramUrl.isEmpty() || vipTelegramUrl.matches(Regex("https://t\\.me/[A-Za-z0-9_]{3,64}"))) { "VIP_TELEGRAM_URL must be https://t.me/<name>" }
    buildConfigField("String", "VIP_TELEGRAM_URL", "\"$vipTelegramUrl\"")

    // Which build made a diagnostic report. CI sets GITHUB_SHA; local builds say "unknown".
    val gitCommit = System.getenv("GITHUB_SHA").orEmpty().take(12).filter { it.isLetterOrDigit() }.ifEmpty { "unknown" }
    val buildTime = if (gitCommit == "unknown") "unknown" else Instant.now().truncatedTo(ChronoUnit.MINUTES).toString()
    buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")
    buildConfigField("String", "BUILD_TIME", "\"$buildTime\"")

    // The release build number the update pop-up compares (the release workflow's run number, also
    // published with each release). 0 for local and test builds, which never show the pop-up.
    val releaseBuild = System.getenv("MAXIMUS_RELEASE_BUILD").orEmpty().trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
    buildConfigField("int", "RELEASE_BUILD", "$releaseBuild")
  }

  val rootDebugKeystore = file("${rootDir}/debug.keystore")
  val base64DebugKeystore = file("${rootDir}/debug.keystore.base64")
  if (!rootDebugKeystore.exists() && base64DebugKeystore.exists()) {
    runCatching {
      val decoded = Base64.getDecoder().decode(base64DebugKeystore.readText().trim())
      rootDebugKeystore.writeBytes(decoded)
    }
  }

  signingConfigs {
    if (rootDebugKeystore.exists()) {
      create("debugConfig") {
        storeFile = rootDebugKeystore
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
      }
    }
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      val kFile = file(keystorePath)
      storeFile = kFile
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      // R8: shrink, optimize and obfuscate the code, then drop resources nothing references. Names that are only
      // reached through JNI, reflection or class-name strings (gomobile libXray, AmneziaWG JNI, tor-android, JSch)
      // are kept in proguard-rules.pro and checked in each release APK by scripts/check-r8-keeps.py.
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Debug builds install alongside the release app and never overwrite it.
      applicationIdSuffix = ".debug"
      versionNameSuffix = "-debug"
      if (rootDebugKeystore.exists() && signingConfigs.findByName("debugConfig") != null) {
        signingConfig = signingConfigs.getByName("debugConfig")
      }
    }
  }
  // Engine ABIs come from one file that scripts/build-engines.sh also reads, so a
  // -PtargetAbi value here always has engine artifacts to go with it.
  providers.gradleProperty("targetAbi").orNull?.let { targetAbi ->
    val engineAbis = rootProject.file("scripts/engine-abis.txt").readLines()
      .map { it.substringBefore('#').trim() }
      .filter { it.isNotEmpty() }
    require(targetAbi in engineAbis) {
      "targetAbi=$targetAbi has no engine build: no script under scripts/engines/ produces an " +
        "artifact for it. Supported ABIs: ${engineAbis.joinToString(", ")} " +
        "(scripts/engine-abis.txt). Pick one of those, or add $targetAbi to that file, to the " +
        "engine scripts and to docs/PINS.md first."
    }
    defaultConfig.ndk.abiFilters.add(targetAbi)
  }
  // Lower-use engines (scripts/engines/downloadable.txt) are left out of the standard APK and downloaded in the app
  // on demand, checked against the pins in assets/engines/downloadable.json (written by
  // scripts/engines/downloadable-manifest.py, so it is covered by the APK signature). -PallEngines=true (or
  // MAXIMUS_ALL_ENGINES=1) builds the full APK with every engine inside, as before.
  val downloadableEngines = rootProject.file("scripts/engines/downloadable.txt").readLines()
    .map { it.substringBefore('#').trim() }
    .filter { it.isNotEmpty() }
  require(downloadableEngines.all { it.matches(Regex("[a-z0-9_]{1,32}")) }) { "scripts/engines/downloadable.txt: bad engine name" }
  val allEngines = (providers.gradleProperty("allEngines").orNull ?: System.getenv("MAXIMUS_ALL_ENGINES").orEmpty())
    .trim().let { it == "true" || it == "1" }
  defaultConfig.buildConfigField("boolean", "ALL_ENGINES", "$allEngines")
  defaultConfig.buildConfigField("String", "DOWNLOADABLE_ENGINES", "\"${downloadableEngines.joinToString(",")}\"")
  // Same path scripts/engines/downloadable-manifest.py writes to by default; empty (no manifest) in local and CI builds.
  sourceSets.getByName("main").assets.srcDir(file("build/generated/engine-manifest"))
  packaging {
    jniLibs {
      useLegacyPackaging = true
      if (!allEngines) downloadableEngines.forEach { excludes.add("**/lib$it.so") }
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
    isCoreLibraryDesugaringEnabled = true
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  lint {
    checkReleaseBuilds = true
    abortOnError = true
    disable.add("InvalidFragmentVersionForActivityResult")
  }

  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

listOf(file("${rootDir}/.env"), file("${rootDir}/.env.example")).forEach { envFile ->
  if (envFile.exists()) {
    runCatching {
      val lines = envFile.readLines()
      val updated = lines.map { line ->
        val trimmed = line.trim()
        if (trimmed.startsWith("GEMINI_API_KEY=") && (trimmed == "GEMINI_API_KEY=" || trimmed == "GEMINI_API_KEY=\"\"")) {
          "GEMINI_API_KEY=DEFAULT_API_KEY"
        } else {
          line
        }
      }
      if (updated != lines) {
        envFile.writeText(updated.joinToString("\n") + "\n")
      }
    }
  }
}

secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

dependencies {
  implementation(files("libs/libXray.aar"))
  coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.camera.camera2)
  implementation(libs.androidx.camera.core)
  implementation(libs.androidx.camera.lifecycle)
  implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.startup.runtime)
  implementation(libs.androidx.work.runtime.ktx)
  implementation(libs.coil.compose)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // OkHttp 5 (Android artifact via Gradle metadata). Retrofit, Moshi and logging-interceptor were never imported and are gone.
  implementation(libs.okhttp)
  implementation("com.github.mwiede:jsch:2.28.9")
  // Ed25519 SSH keys for Maximus Manager (JSch bc.* classes). MIT licence.
  implementation("org.bouncycastle:bcprov-jdk18on:1.81")
  implementation(libs.snakeyaml)
  // Tor for the Tor engine (BSD-3-Clause); its bridges run in lyrebird, built by scripts/engines/lyrebird.sh.
  // 0.4.9.6 is the newest release whose AAR still declares minCompileSdk=36 (0.4.9.6.2 and later need 37;
  // Maven Central AAR sha256 45dfecd0ef3acd82bbab41ff733db3e3853e5fe417266cb578d2d46e2274a0bc). It is plain Java, so its
  // newer Kotlin standard library is left out to keep the app's own.
  implementation("info.guardianproject:tor-android:0.4.9.17") { exclude(group = "org.jetbrains.kotlin") }
  implementation("info.guardianproject:jtorctl:0.4.5.7")
  implementation(libs.zxing.core)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.json)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
  // Maximus Manager: a real SSH server inside the unit tests (Apache-2.0, CC0).
  testImplementation("org.apache.sshd:sshd-core:2.16.0")
  testImplementation("net.i2p.crypto:eddsa:0.3.0")
  testImplementation("com.squareup.okhttp3:okhttp-tls:5.5.1")
  testImplementation(libs.robolectric)
  testImplementation(libs.androidx.work.testing)
  testImplementation(libs.roborazzi)
  testImplementation(libs.roborazzi.compose)
  testImplementation(libs.roborazzi.junit.rule)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
}

// Native integration fixtures are real test outputs, including when Gradle restores test results.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
  // TEMP DEBUG (revert before merge)
  testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
  System.getenv("MAXIMUS_SERVERLESS_FIXTURES")?.takeIf { it.isNotBlank() }?.let {
    outputs.dir(it)
    outputs.dir(File(it).parentFile.resolve("host-fixtures"))
    outputs.file(File(it).parentFile.resolve("aether-options.json"))
  }
  System.getenv("MAXIMUS_SINGBOX_FIXTURES")?.takeIf { it.isNotBlank() }?.let { outputs.dir(it) }
}
