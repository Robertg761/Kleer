plugins { alias(libs.plugins.android.library); alias(libs.plugins.kotlin.android) }
android {
    namespace = "app.kleer.playback"
    compileSdk = 35
    // Standalone instrumentation APKs otherwise target minSdk (28) and can be rejected by Play Protect.
    testOptions.targetSdk = 35
    buildToolsVersion = "35.0.0"
    ndkVersion = "27.2.12479018"
    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        // Deliberate playback failures for checking recovery on a real device (PlaybackFaults): -Pkleer.faults=true.
        buildConfigField("boolean", "FAULT_INJECTION", (providers.gradleProperty("kleer.faults").orNull == "true").toString())
    }
    buildFeatures { buildConfig = true }
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/torrentJniLibs"))
    // Media3 1.5.1's FFmpeg audio extension: vendored Java glue plus an in-tree native build (scripts/build-ffmpeg.sh).
    sourceSets["main"].java.srcDir(rootProject.file("vendor/media3-decoder-ffmpeg/java"))
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/ffmpegJniLibs"))
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/torrentNoticeAssets"))
    sourceSets["androidTest"].assets.srcDir(layout.buildDirectory.dir("generated/torrentTestAssets"))
    packaging { jniLibs { keepDebugSymbols += setOf("**/libtorrent4j.so", "**/libkleer_piececopy.so", "**/libffmpegJNI.so") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
val torrentVersion = "2.1.0-39"
val torrentModules = listOf("libtorrent4j", "libtorrent4j-android-arm", "libtorrent4j-android-arm64", "libtorrent4j-android-x86_64")
val pinnedTorrentArtifacts by configurations.creating {
    isCanBeResolved = true
    isCanBeConsumed = false
    isTransitive = false
}
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.libtorrent4j") {
            check(requested.name in torrentModules && requested.version == torrentVersion) {
                "Only pinned libtorrent4j $torrentVersion artifacts are supported"
            }
        }
    }
}
val verifyTorrentDependencies by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    inputs.files(pinnedTorrentArtifacts)
    inputs.file(rootProject.file("vendor/libtorrent4j/2.1.0-39.json"))
    inputs.file(rootProject.file("scripts/verify-torrent-dependencies.py"))
    doFirst {
        commandLine(listOf("python3", "scripts/verify-torrent-dependencies.py", "vendor/libtorrent4j/2.1.0-39.json") +
            pinnedTorrentArtifacts.files.sortedBy { it.name }.map { it.absolutePath })
    }
}
val bundleTorrentNotices by tasks.registering(Sync::class) {
    from(rootProject.file("vendor/licenses/torrent"))
    into(layout.buildDirectory.dir("generated/torrentNoticeAssets/third_party/torrent"))
}
val bundleTorrentFixtures by tasks.registering(Sync::class) {
    from(rootProject.file("fixtures/media/test-pattern.mp4"))
    from(rootProject.file("fixtures/torrents/test-pattern.torrent"))
    into(layout.buildDirectory.dir("generated/torrentTestAssets/torrent-fixtures"))
}
val buildTorrentJni by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("bash", "scripts/build-torrent-jni.sh")
    inputs.files("src/main/cpp/piece_copy.c", rootProject.file("scripts/build-torrent-jni.sh"),
        rootProject.file("scripts/android-env.sh"), rootProject.file("scripts/android-clang.sh"))
    outputs.dir(layout.buildDirectory.dir("generated/torrentJniLibs"))
    // This tiny build also verifies the active workspace toolchain on every build.
    outputs.upToDateWhen { false }
}
// FFmpeg is configured and compiled once per ABI (cached in .toolchains/ffmpeg); the JNI library relinks when its inputs change.
val buildFfmpegJni by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("bash", "scripts/build-ffmpeg.sh")
    inputs.files(rootProject.file("scripts/build-ffmpeg.sh"), rootProject.file("scripts/android-env.sh"),
        rootProject.file("scripts/android-clang.sh"), rootProject.file("vendor/media3-decoder-ffmpeg/jni/ffmpeg_jni.cc"))
    inputs.property("abis", System.getenv("KLEER_ABIS") ?: "arm64-v8a,armeabi-v7a,x86_64")
    outputs.dir(layout.buildDirectory.dir("generated/ffmpegJniLibs"))
}
tasks.named("preBuild").configure {
    dependsOn(verifyTorrentDependencies, buildTorrentJni, buildFfmpegJni, bundleTorrentNotices, bundleTorrentFixtures)
}
dependencies {
    torrentModules.forEach { module ->
        add(pinnedTorrentArtifacts.name, "org.libtorrent4j:$module:$torrentVersion")
        add(if (module == "libtorrent4j") "implementation" else "runtimeOnly", "org.libtorrent4j:$module:$torrentVersion") {
            version { strictly(torrentVersion) }
        }
    }
    api(project(":core-bridge"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    api("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.5.1")
    implementation("androidx.media3:media3-exoplayer-smoothstreaming:1.5.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.5.1")
    api("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Annotations used by the vendored Media3 FFmpeg sources (checker-qual is compileOnly upstream too; androidx.annotation
    // is already on the runtime path through Media3 at 1.6.0).
    compileOnly("org.checkerframework:checker-qual:3.13.0")
    implementation("androidx.annotation:annotation:1.6.0")
    testImplementation(libs.junit)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

// Controlled native torrent journey: test-only sources and original media input.
android.sourceSets["androidTest"].java.srcDir(rootProject.file("test-support/torrent-journey/src"))
android.sourceSets["androidTest"].assets.srcDir(layout.buildDirectory.dir("generated/torrentJourneyAssets"))
val bundleTorrentJourneyAsset by tasks.registering(Sync::class) {
    from(rootProject.file("fixtures/media/test-pattern.mp4"))
    into(layout.buildDirectory.dir("generated/torrentJourneyAssets/torrent-journey"))
}
tasks.matching { it.name == "preDebugAndroidTestBuild" }.configureEach { dependsOn(bundleTorrentJourneyAsset) }
