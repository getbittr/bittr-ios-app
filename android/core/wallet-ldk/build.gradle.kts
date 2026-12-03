plugins {
    // No `kotlin.android` alias: AGP 9 brings Kotlin support built in and
    // fails the build if the plugin is applied on top of it.
    alias(libs.plugins.android.library)
}

// The real binding of :core:wallet, against ldk-node + BDK (BIT-6).
//
// Layering rule inside this module, and the reason the tests below can run on
// the JVM at all: everything that decides *what to do with the user's funds*
// — the seed-import guard, the state discriminator, the quarantine path, the
// blob classification — is written against `java.io.File` and injected
// interfaces, with no ldk-node, BDK or Android Keystore type in its signature.
// Those types appear only in the adapters that sit at the edge.
//
// This is not tidiness. bdk-android and ldk-node-android are UniFFI wrappers
// over native `.so` files and the Android Keystore is a device service, so any
// decision expressed in terms of them is provable only on an emulator. The
// definition of done asks for a named test per claim; a claim whose test needs
// an emulator that CI does not have yet is a claim with no test.
android {
    namespace = "com.bittr.android.core.wallet.ldk"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = false
        }
    }

    // Fixtures both test source sets need. `androidTest` cannot see `test`, and
    // the pinned iOS derivation vector is used on both sides — by the JVM tests
    // through bitcoin-kmp, and by `BdkAccountXpubParityTest` through BDK's native
    // binding. Copying it into androidTest would make the parity test compare an
    // implementation against a stale expectation of itself, so the constant is
    // shared instead. Keep this directory to fixtures only; tests belong in the
    // source set that can run them.
    sourceSets {
        getByName("test").kotlin.srcDir("src/sharedTest/kotlin")
        getByName("androidTest").kotlin.srcDir("src/sharedTest/kotlin")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// **What this module's guards read, said out loud to Gradle (BIT-113).**
//
// `WalletSourceTree` opens `src/main` and `src/test` by path at runtime, and
// `DiscriminatorSpecTest` reads `SeedDiscriminator.kt` the same way. Unlike
// `:app`'s guards — which reach outside this task's world entirely and were
// measurably being skipped — these files do reach the test task already, as
// compiled classes on its classpath, so most edits to them do invalidate it.
//
// That is not the same as being declared, and the difference is the whole
// subject of BIT-113. "The bytecode changes too" is a property of the Kotlin
// compiler, it holds for some edits and not others (a comment or a reformat
// changes the source these guards read and nothing on the classpath), and it is
// not a thing the next person adding a guard here will re-derive before
// trusting a green run. One line makes it a fact about the build instead.
tasks.withType<Test>().configureEach {
    inputs.dir(layout.projectDirectory.dir("src"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("sourcesReadAtRuntime")
}

dependencies {
    api(project(":core:wallet"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)

    // BIP39/BIP32 on the JVM. `api` because the account-xpub type is part of
    // the discriminator's surface.
    api(libs.bitcoin.kmp)
    implementation(libs.secp256k1.jni.android)

    // The native bindings. Nothing under `seed/`, `state/` or `bip/` may
    // reference these — see WalletLayeringGuardTest, which enforces it.
    implementation(libs.bdk.android)
    implementation(libs.ldk.node.android)

    testImplementation(project(":core:wallet-seed"))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // The JNI half of secp256k1 for host-side tests. Without it every
    // derivation test fails at first use with an unsatisfied link error.
    testImplementation(libs.secp256k1.jni.jvm)

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
