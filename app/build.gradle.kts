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

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Built-in Kotlin takes jvmTarget from compileOptions.targetCompatibility. No kotlinOptions block.
}

dependencies {
    // ADB client (R1, D-confirmed): Kadb pinned at 2.1.4. Apache-2.0.
    implementation(libs.kadb)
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
