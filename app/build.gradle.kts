import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.shortvideo.downloader"
    compileSdk = 36
    // 显式锁定，避免 AGP 8.13 默认去拉 build-tools 35（本机装的是 36.0.0）。
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.shortvideo.downloader"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.0.0"

        // yt-dlp ships a CPython runtime + ffmpeg as native libs. Packing every
        // ABI would produce a ~101 MB APK; the target handset is arm64-v8a only,
        // so a single ABI keeps the download at ~38 MB (measured, see
        // android-app/YTDLP.md).
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    /**
     * `extractNativeLibs=true` is a hard lifeline, not an optimisation.
     *
     * youtubedl-android runs CPython by exec'ing `nativeLibraryDir/libpython.so`
     * (it disguises the interpreter as a JNI library so the platform unpacks it
     * with mode 0755). With `extractNativeLibs=false` the .so files stay inside
     * the APK, `nativeLibraryDir` is empty, argv[0] does not exist and
     * initialisation dies with an unhelpful error.
     *
     * Do not "optimise" this to false to save APK size — it breaks yt-dlp only.
     * useLegacyPackaging must agree with it, hence both are set together.
     */
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // Release signing reads from keystore.properties next to the keystore, so
    // no password ever lands in a tracked file. When the properties file is
    // absent (fresh clone, CI), release builds come out unsigned rather than
    // failing — an unsigned APK is obviously unsigned, which is safer than a
    // build that silently picks up a debug key.
    signingConfigs {
        val propsFile = rootProject.file("keystore/keystore.properties")
        if (propsFile.isFile) {
            val props = Properties()
            propsFile.inputStream().use { stream -> props.load(stream) }
            create("release") {
                storeFile = rootProject.file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // The contract parity test lives in the unit-test source set and
            // reads fixtures/ from the repo, so debug must not strip anything.
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        // BuildConfig.DEBUG gates the debug-only yt-dlp probe hook. AGP 8 turns
        // BuildConfig generation off by default, so it must be asked for.
        buildConfig = true
    }

    testOptions {
        unitTests {
            // The parity test only needs the JVM + the repo's fixtures; no
            // emulated Android resources, no Robolectric, no device.
            isIncludeAndroidResources = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// The parity/input tests read `fixtures/` and `contracts/` at the repo root, i.e.
// files OUTSIDE this module. Gradle does not watch those by default, so editing a
// corpus case left the test task UP-TO-DATE and the suite reported green without
// running — a false green observed during review item B1. Declaring them as task
// inputs forces a re-run whenever the corpus changes.
//
// This module is the repo root when checked out standalone. In the workspace it
// was developed in, it sat one level down and the corpus lived in the parent; that
// layout made the test task depend on a directory no clone would have, so the
// lookup now prefers the module itself and only falls back to the parent.
private val corpusRoot: File = listOf(rootProject.projectDir, rootProject.projectDir.parentFile)
    .firstOrNull { File(it, "fixtures/input").isDirectory && File(it, "contracts/CONTRACT.md").exists() }
    ?: rootProject.projectDir

tasks.withType<Test>().configureEach {
    inputs.dir(File(corpusRoot, "fixtures/input")).withPropertyName("inputCorpus")
    inputs.dir(File(corpusRoot, "fixtures/positive")).withPropertyName("positiveCorpus")
    inputs.dir(File(corpusRoot, "fixtures/negative")).withPropertyName("negativeCorpus")
    inputs.dir(File(corpusRoot, "fixtures/raw")).withPropertyName("rawSnapshots")
    inputs.file(File(corpusRoot, "contracts/CONTRACT.md")).withPropertyName("contractDoc")
    inputs.file(File(corpusRoot, "fixtures/measurements.json")).withPropertyName("measurements")
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Transfer engine: Range resume, manual redirect accounting, streaming.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // yt-dlp (P2 provider) — loaded from app/libs because jitpack.io answers 500
    // on this network, and the AARs are already mirrored locally. Pinning the
    // file names keeps the build offline-capable.
    //
    // 0.14.0 is deliberate: jitpack never built 0.16+ (upstream is at 0.18.1),
    // so 0.14.0/0.15.0 are the only resolvable versions.
    implementation(files("libs/library-0.14.0.aar"))
    implementation(files("libs/common-0.14.0.aar"))
    implementation(files("libs/ffmpeg-0.14.0.aar"))

    // Transitive deps of library-0.14.0 (declared in its POM, which files()
    // does not read).
    //
    // commons-compress is the one that bites: `youtubedl-common`'s ZipUtils
    // calls `new ZipFile(File)` from org.apache.commons.compress, and without
    // it the JVM raises NoClassDefFoundError — an *Error*, not an Exception,
    // so the library's own `catch (Exception)` never sees it and its
    // deleteQuietly cleanup never runs. The visible symptom is an empty
    // `no_backup/youtubedl-android/packages/ffmpeg/` directory, which looks
    // like "unzip was interrupted" and sends you chasing the wrong thing.
    //
    // 1.12 is the exact version the library's own POM declares, so the runtime
    // behaviour matches what its author tested against. Do not bump casually:
    // ZipUtils uses the single-argument `ZipFile(File)` constructor, which is
    // deprecated from 1.21 onward.
    implementation("org.apache.commons:commons-compress:1.12")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.9.8")
    implementation("com.fasterxml.jackson.core:jackson-annotations:2.9.8")
    implementation("com.fasterxml.jackson.core:jackson-core:2.9.8")
    implementation("commons-io:commons-io:2.5")

    // JVM-only: proves the Kotlin parser reproduces fixtures/positive/*.json
    // from fixtures/raw/*.json, i.e. "two implementations, one contract".
    testImplementation("junit:junit:4.13.2")
}
