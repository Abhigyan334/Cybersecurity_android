import java.io.File
import java.security.SecureRandom

// LDAH harness (:app module). Root build per D39: run from the repo root,
// for example ./gradlew :app:assembleDebug.
// AGP 9 has built-in Kotlin: do NOT apply org.jetbrains.kotlin.android.
// KGP floor is 2.2.10; AGP 9.5.0 brings in KGP 2.2.10 at runtime. No Kotlin plugin is applied.
// Kadb 2.1.4 is built with Kotlin 2.4.0 (metadata 2.4.0), which KGP 2.2.10 cannot read.
// So KGP is raised on the buildscript classpath to 2.5.0 (the supported way for built-in Kotlin).
buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
    }
}

plugins {
    alias(libs.plugins.android.application)
}

// D104 (Slice 22): CI generates assets/ldah_provisioning.json at build time from Gradle
// properties (stub URL + random 128-bit inventory_id). Without -Pldah.provisioning.url the
// asset is absent and the app behaves exactly as before (attended, manual settings).
// Production provisioning is produced by the operator's build step (see RUNBOOK.md).
val provisioningUrl = providers.gradleProperty("ldah.provisioning.url")
val provisioningMode = providers.gradleProperty("ldah.provisioning.mode").orElse("unattended")
val provisioningIndicator = providers.gradleProperty("ldah.provisioning.indicator").orElse("off")
// D127 (Slice 25): optional raw JSON array for provisioning ice_servers (absent = one public STUN).
val provisioningIceServers = providers.gradleProperty("ldah.provisioning.ice_servers")
val provisioningAssetsDir = layout.buildDirectory.dir("generated/provisioning/assets")
val generateProvisioning = tasks.register("generateProvisioning") {
    inputs.property("url", provisioningUrl.orElse(""))
    inputs.property("mode", provisioningMode)
    inputs.property("indicator", provisioningIndicator)
    inputs.property("iceServers", provisioningIceServers.orElse(""))
    outputs.dir(provisioningAssetsDir)
    doLast {
        val dir = provisioningAssetsDir.get().asFile
        val out = File(dir, "ldah_provisioning.json")
        if (!provisioningUrl.isPresent) {
            out.delete()
            return@doLast
        }
        dir.mkdirs()
        val random = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in random) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(alphabet[(buffer shr bits) and 0x1F])
            }
        }
        if (bits > 0) sb.append(alphabet[(buffer shl (5 - bits)) and 0x1F])
        val inventory = sb.toString()
        val url = provisioningUrl.get()
        val mode = provisioningMode.get()
        val indicator = provisioningIndicator.get()
        val iceRaw = provisioningIceServers.orNull?.trim()?.takeIf { it.isNotEmpty() }
        val iceField = if (iceRaw != null) ",\"ice_servers\":$iceRaw" else ""
        out.writeText(
            "{\"inventory_id\":\"$inventory\",\"mode\":\"$mode\",\"signalling_url\":\"$url\",\"indicator\":\"$indicator\"$iceField}\n",
        )
    }
}

tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(generateProvisioning) }

android {
    namespace = "dev.ldah.harness"
    // compileSdk 37 needs AGP >= 9.1.1 and Gradle >= 9.3.1 (D35). Pinned: AGP 9.5.0, Gradle 9.6.0.
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.ldah.harness"
        // minSdk 24 (< 28). Conscrypt stays for pairing only (D36, README platform decisions).
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-skeleton"
        // D81: keep only the two ABIs the lab phones and the CI emulator need.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    // D104: the generated provisioning asset directory (empty unless the Gradle property is set).
    sourceSets {
        getByName("main") {
            assets.srcDir(provisioningAssetsDir.get().asFile)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Built-in Kotlin takes jvmTarget from compileOptions.targetCompatibility. No kotlinOptions block.
}

dependencies {
    // ADB client (R1, D-confirmed): Kadb pinned at 2.1.4. Apache-2.0.
    implementation(libs.kadb)
    // D121 (Slice 24): androidx.core FileProvider for the hand-off installer URI.
    implementation(libs.androidx.core)
    // Kadb.pair is suspend. Kadb declares coroutines only on its runtime classpath, so add it
    // explicitly to make runBlocking compile-visible (D46). Same version Kadb brings in.
    implementation(libs.kotlinx.coroutines.core)
    // Conscrypt for the pairing SSLContext on Android below API 28 only (D36).
    // Explicit provider in the pairing code, never installed globally.
    implementation(libs.conscrypt.android)
    // D81: WebRTC data channels only (Apache-2.0, io.getstream:stream-webrtc-android:1.3.10).
    // No media, no camera/microphone permissions; ICE servers come from runtime config.
    implementation(libs.webrtc.android)

    // Slice 4: audit ledger unit tests.
    testImplementation(libs.junit)
    // D42 rung 1c: Robolectric runner smoke test. Test-only.
    testImplementation(libs.robolectric)
}

// D42 rung 1c: the JVM unit tests use Robolectric's JVM Conscrypt (conscrypt-openjdk-uber).
// conscrypt-android has no desktop native library, so keep it off the unit-test classpath.
configurations.configureEach {
    if (name.endsWith("UnitTestRuntimeClasspath") || name.endsWith("UnitTestCompileClasspath")) {
        exclude(group = "org.conscrypt", module = "conscrypt-android")
    }
}

// D42 rung 1a: the manifest assertions read the merged manifest from the built APK
// (aapt2), so the debug APK must exist before testDebugUnitTest runs.
tasks.withType<Test>().configureEach {
    if (name == "testDebugUnitTest") {
        dependsOn("assembleDebug")
        systemProperty(
            "ldah.apk",
            layout.buildDirectory.file("outputs/apk/debug/app-debug.apk").get().asFile.absolutePath,
        )
    }
}
