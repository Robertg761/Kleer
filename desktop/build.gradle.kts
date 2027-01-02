import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.0.21"
    kotlin("plugin.compose") version "2.0.21"
    kotlin("plugin.serialization") version "2.0.21"
    id("org.jetbrains.compose") version "1.7.3"
}

group = "app.kleer"
// Release builds pass -Pkleer.version=X.Y.Z (the app's version, app/build.gradle.kts); installers need three numeric parts.
version = (findProperty("kleer.version") as String?) ?: "0.1.1"

val repo = rootDir.parentFile
val shared = repo.resolve("app/src/main/java")
val bridge = repo.resolve("core-bridge/src/main/java")
val playback = repo.resolve("playback/src/main/java")

kotlin {
    jvmToolchain(17)
    sourceSets.main {
        kotlin.srcDir("src/main/kotlin")
        kotlin.srcDir("src/shims/kotlin")
        kotlin.srcDir("src/overrides/kotlin")
        kotlin.srcDir(bridge)
        kotlin.srcDir(playback)
        kotlin.srcDir(shared)
    }
}

// Android-only sources the desktop build leaves out entirely (Media3/ExoPlayer, Android services, the Activity).
// Shared files the desktop changes live under src/overrides/kotlin instead; everything else in app/, core-bridge/
// and playback/ compiles as is.
val androidOnly = listOf(
    // playback: Media3/ExoPlayer and Android services
    "app/kleer/playback/Bdav.kt", "app/kleer/playback/DeclaredFrameRate.kt", "app/kleer/playback/DolbyVisionFallback.kt",
    "app/kleer/playback/EmbeddedSubtitleCues.kt",
    "app/kleer/playback/ExternalSubtitles.kt", "app/kleer/playback/FrameRateEstimator.kt", "app/kleer/playback/Media3Engine.kt",
    "app/kleer/playback/Media3PlaybackSignals.kt", "app/kleer/playback/NetworkMonitor.kt", "app/kleer/playback/NoRangeCache.kt",
    "app/kleer/playback/PlaybackErrors.kt", "app/kleer/playback/PlaybackFaults.kt", "app/kleer/playback/PlaybackRenderers.kt",
    "app/kleer/playback/PlaybackService.kt", "app/kleer/playback/PlaybackSessionPlayer.kt",
    "app/kleer/playback/PrivateTorrentDataSource.kt",
    "app/kleer/playback/torrent/TorrentDataSource.kt", "app/kleer/playback/RangeSupport.kt", "app/kleer/playback/SecureHttp.kt",
    "app/kleer/playback/SoundDelaySink.kt", "app/kleer/playback/ClearerVoicesProcessor.kt",
    // app
    "app/kleer/platform/PlatformEntryActivity.kt", "app/kleer/platform/PlatformRequests.kt", "app/kleer/platform/SearchIntents.kt",
    "app/kleer/platform/SearchSuggestionsProvider.kt",
    "app/kleer/MainActivity.kt", "app/kleer/SystemBars.kt", "app/kleer/home/WatchNext.kt", "app/kleer/imports/ImportIntentInput.kt",
    "app/kleer/addons/AddonIntentInput.kt", "app/kleer/player/SeekControl.kt",
    // in-app updates install APKs (the updater and ReleaseInfo have desktop stand-ins under src/overrides)
    "app/kleer/update/UpdateFileProvider.kt", "app/kleer/ui/UpdateSheet.kt", "app/kleer/ui/ArtworkCache.kt",
)
// A file under src/overrides/kotlin replaces the shared file at the same relative path.
val overrides = file("src/overrides/kotlin")
val sharedRoots = listOf(shared, bridge, playback)
sourceSets.main {
    kotlin.exclude { element ->
        val file = element.file
        val root = sharedRoots.firstOrNull { file.startsWith(it) } ?: return@exclude false
        val relative = file.relativeTo(root).invariantSeparatorsPath
        relative in androidOnly || overrides.resolve(relative).isFile
    }
}

// Native libraries are built for the OS Gradle runs on: Linux/Windows x64 or macOS arm64.
val windows = System.getProperty("os.name").startsWith("Windows")
val mac = System.getProperty("os.name").startsWith("Mac")
if (mac) require(System.getProperty("os.arch") == "aarch64") { "Use an Apple Silicon JDK" }
val nativeOs = if (mac) "macos" else if (windows) "windows" else "linux"
val arch = if (mac) "arm64" else "x64"
val appResourcesNative = layout.buildDirectory.dir("appResources/$nativeOs-$arch")
// mpv loads Lua scripts and OSD fonts from real files. Compose packages common/ on every OS.
val playerResources = layout.buildDirectory.dir("appResources/common")
val preparePlayerControls by tasks.registering(Sync::class) {
    from("src/main/mpv")
    from("src/main/resources/fonts") {
        include("manrope-500.ttf", "manrope-700.ttf")
        into("osd-fonts")
    }
    from("src/main/resources/fonts/MANROPE-OFL.txt")
    into(playerResources)
}

// libtorrent's JNI library, taken out of its jar next to Kleer's own (Main points libtorrent4j.jni.path at it).
val torrentNative by configurations.creating
val extractTorrentNative by tasks.registering(Sync::class) {
    from(torrentNative.elements.map { jars -> jars.map { zipTree(it) } }) {
        include("lib/x86_64/libtorrent4j.so", "lib/x86_64/libtorrent4j.dll", "lib/arm64/libtorrent4j.dylib")
        eachFile { path = name }
    }
    includeEmptyDirs = false
    into(layout.buildDirectory.dir("torrentNative"))
}

// The Stremio core and the torrent JNI helper, built for this host (scripts/build-native.sh, or build-native.ps1 on
// Windows, which also fetches libmpv).
val buildNative by tasks.registering(Exec::class) {
    // PowerShell 7 when installed (CI runners), else the Windows PowerShell every Windows has.
    val shell = if (windows && System.getenv("PATH").orEmpty().split(';').any { File(it, "pwsh.exe").isFile }) "pwsh" else "powershell"
    if (windows) commandLine(shell, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "scripts/build-native.ps1")
    else commandLine("bash", "scripts/build-native.sh")
    outputs.dir(appResourcesNative)
    outputs.upToDateWhen { false } // Cargo decides freshness.
    dependsOn(extractTorrentNative)
    doLast { copy { from(extractTorrentNative); into(appResourcesNative) } }
}
tasks.matching { it.name in setOf("run", "prepareAppResources", "createDistributable", "runDistributable") }.configureEach {
    dependsOn(buildNative, preparePlayerControls)
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")
    implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("io.coil-kt.coil3:coil-compose:3.0.4")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.0.4")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.datastore:datastore-preferences-core:1.1.7")
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-39")
    torrentNative("org.libtorrent4j:libtorrent4j-$nativeOs:2.1.0-39")
    implementation("net.java.dev.jna:jna:5.15.0")
    testImplementation(kotlin("test"))
    testImplementation(compose.desktop.uiTestJUnit4)
}

compose.desktop {
    application {
        mainClass = "app.kleer.desktop.MainKt"
        // awtAppClassName gives the window the X11 class "kleer" (window rules, .desktop StartupWMClass).
        jvmArgs += "-Dkleer.version=${project.version}"
        if (!mac && !windows) jvmArgs += "--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED"
        nativeDistributions {
            appResourcesRootDir.set(layout.buildDirectory.dir("appResources"))
            targetFormats(TargetFormat.Deb, TargetFormat.Msi, TargetFormat.Dmg)
            packageName = "Kleer"
            packageVersion = project.version.toString()
            vendor = "Kleer"
            description = "Kleer media player"
            // Beyond the default jlink set: suggestRuntimeModules, plus DNS (java.naming) and EC TLS ciphers (jdk.crypto.ec).
            modules("java.instrument", "jdk.httpserver", "jdk.unsupported", "java.naming", "jdk.crypto.ec")
            macOS {
                bundleID = "app.kleer.desktop"
                // jpackage requires a positive major. Keep Sparkle's CFBundleVersion increasing across 0.x -> 1.x.
                packageVersion = project.version.toString().let { "${it.substringBefore('.').toInt() + 1}.${it.substringAfter('.')}" }
                iconFile.set(project.file("packaging/kleer.icns"))
            }
            linux { iconFile.set(project.file("packaging/kleer.png")); debMaintainer = "kleer@users.noreply.github.com" }
            windows {
                iconFile.set(project.file("packaging/kleer.ico"))
                menu = true; shortcut = true; perUserInstall = true; dirChooser = true
                // Fixed, so a newer installer upgrades the installed Kleer instead of adding a second one.
                upgradeUuid = "6f2b0b8e-1f43-4d7a-9a53-2b8d5f0c7e11"
            }
        }
    }
}

// Test the packaged controls and real libmpv without opening a window or an audio device.
tasks.test {
    inputs.files(preparePlayerControls)
    if (mac) {
        inputs.property("macRenderer", System.getenv("KLEER_MAC_RENDERER").orEmpty())
        inputs.property("requireGpu", System.getenv("KLEER_REQUIRE_GPU").orEmpty())
        inputs.files(repo.resolve("fixtures/media/test-pattern.mp4"), repo.resolve("fixtures/torrents/test-pattern.torrent"))
    }
    systemProperty("java.awt.headless", "true")
    // The real desktop shell and image loader may initialize settings and disk caches in tests.
    val profile = temporaryDir.resolve("profile")
    systemProperty("user.home", profile.absolutePath)
    for (key in listOf("XDG_DATA_HOME", "XDG_CACHE_HOME", "APPDATA", "LOCALAPPDATA")) {
        environment(key, profile.resolve(key).absolutePath)
    }
    if (mac || windows) {
        val resources = tasks.named("prepareAppResources")
        inputs.files(resources)
        val path = resources.get().outputs.files.singleFile.absolutePath
        systemProperty("compose.application.resources.dir", path)
        systemProperty("jna.library.path", path)
    } else systemProperty("compose.application.resources.dir", playerResources.get().asFile.absolutePath)
}

// Opt-in because timing depends on the GPU, system load and power mode. Keep the smoke
// tests above deterministic and let this run the packaged controls and real decoder.
if (mac) tasks.register<JavaExec>("benchmarkMacPlayback") {
    group = "verification"
    description = "Measure offscreen macOS playback and Swing responsiveness with local synthetic video."
    dependsOn(tasks.testClasses, buildNative, preparePlayerControls)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("app.kleer.desktop.mpv.MacPlaybackBenchmark")
    maxHeapSize = "768m"
    systemProperty("java.awt.headless", "true")
    systemProperty("user.home", temporaryDir.absolutePath)
    systemProperty("jna.library.path", appResourcesNative.get().asFile.absolutePath)
    systemProperty("compose.application.resources.dir", playerResources.get().asFile.absolutePath)
}

// This separate check needs a logged-in macOS session, but never puts its window on a display.
if (mac) tasks.register<JavaExec>("checkMacPlaybackWindow") {
    group = "verification"
    description = "Verify the actual offscreen Mac window through loading, playback, resizing and stop."
    val resources = tasks.named("prepareAppResources")
    dependsOn(tasks.testClasses, resources)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("app.kleer.desktop.mpv.MacPlaybackWindowCheck")
    systemProperty("apple.awt.UIElement", "true")
    systemProperty("user.home", temporaryDir.absolutePath)
    systemProperty("compose.application.resources.dir", resources.get().outputs.files.singleFile.absolutePath)
}
