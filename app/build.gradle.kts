plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "cc.qualia.depthplay"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "cc.qualia.depthplay"
        minSdk = 34
        targetSdk = 36
        versionCode = 32
        versionName = "0.14.2"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release") } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    // Release signing comes from ~/.gradle/gradle.properties (ISO_KEYSTORE, ISO_KEYSTORE_PASSWORD, ISO_KEY_ALIAS).
    // Without those the release build falls back to the debug key so the project still builds for anyone.
    val ks = providers.gradleProperty("ISO_KEYSTORE").orNull
    signingConfigs {
        if (ks != null) create("release") {
            storeFile = file(ks)
            storePassword = providers.gradleProperty("ISO_KEYSTORE_PASSWORD").get()
            keyAlias = providers.gradleProperty("ISO_KEY_ALIAS").get()
            keyPassword = providers.gradleProperty("ISO_KEYSTORE_PASSWORD").get()
        }
    }
    buildTypes {
        debug { isJniDebuggable = false }
        release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName(if (ks != null) "release" else "debug") }
    }
    buildFeatures { compose = true }
    // unit tests run Media3 parsers on the desktop: Android calls they make (logging) just return defaults
    testOptions { unitTests.isReturnDefaultValues = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

// The release notes in docs/releases go into the app (assets/notes) for What's new at the bottom of Settings.
abstract class CopyNotes : DefaultTask() {
    @get:InputDirectory abstract val from: DirectoryProperty
    @get:OutputDirectory abstract val out: DirectoryProperty
    @TaskAction fun go() {
        val d = out.get().asFile.resolve("notes"); d.deleteRecursively(); d.mkdirs()
        from.get().asFile.listFiles { f -> f.name.matches(Regex("v[0-9.]+\\.md")) }?.forEach { it.copyTo(d.resolve(it.name), true) }
    }
}
val copyNotes = tasks.register<CopyNotes>("copyReleaseNotes") { from.set(rootProject.layout.projectDirectory.dir("docs/releases")) }
androidComponents { onVariants { v -> v.sources.assets?.addGeneratedSourceDirectory(copyNotes, CopyNotes::out) } }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.xr.scenecore:scenecore:1.0.0")
    implementation("androidx.xr.runtime:runtime:1.0.0")
}

dependencies {
    implementation("androidx.xr.arcore:arcore:1.0.0")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")   // streams Plex converts (only when asked to, or when the original won't play)
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("com.hierynomus:smbj:0.14.0")
    testImplementation("junit:junit:4.13.2")
}
