plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}
/** Kleer's version, X.Y.Z. scripts/version.py reads it from this line. */
val kleerVersion = "0.1.12"

android {
    namespace = "app.kleer"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    ndkVersion = "27.2.12479018"
    defaultConfig {
        applicationId = "app.kleer"
        minSdk = 28
        targetSdk = 35
        // The app's version. A push to main with a version that has no GitHub release yet publishes it
        // (.github/workflows/release.yml), and installed apps offer it as an update: raise it to ship a release.
        val version = (findProperty("kleer.version") as String?) ?: kleerVersion
        versionName = version
        versionCode = (findProperty("kleer.versionCode") as String?)?.toInt()
            ?: version.split('.').map { it.toInt() }.let { (major, minor, patch) -> major * 1_000_000 + minor * 1_000 + patch }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += (System.getenv("KLEER_ABIS") ?: "arm64-v8a,armeabi-v7a,x86_64").split(",") }
        // Simkl's client id (feature 19): never committed. -Pkleer.simklClientId=… or KLEER_SIMKL_CLIENT_ID; empty: paste it in Settings.
        val simklClientId = (findProperty("kleer.simklClientId") as String?) ?: System.getenv("KLEER_SIMKL_CLIENT_ID") ?: ""
        buildConfigField("String", "SIMKL_CLIENT_ID", "\"" + simklClientId.filter { it.isLetterOrDigit() || it == '-' || it == '_' } + "\"")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildTypes { release {
        isMinifyEnabled = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        // A personal, sideloaded app: the release build uses this workspace's debug key, so it installs over the
        // debug build with `adb install -r` and keeps the app's data.
        signingConfig = signingConfigs.getByName("debug")
    } }
    packaging { jniLibs {
        useLegacyPackaging = false
        // DataStore 1.1.7 loads this JNI only for MultiProcessCoordinator.
        // Playback preferences use FileStorage's default SingleProcessCoordinator.
        excludes += "**/libdatastore_shared_counter.so"
        // Preserve the verified upstream torrent artifacts and owned JNI helper.
        keepDebugSymbols += setOf("**/libstremio_core_kotlin.so", "**/libtorrent4j.so", "**/libkleer_piececopy.so")
    } }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/noticeAssets"))
    // The player's television overlay is rendered and driven with remote keys on the JVM (Robolectric).
    testOptions { unitTests { isIncludeAndroidResources = true } }
}
val bundleThirdPartyNotices by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("generated/noticeAssets/third_party"))
    from(rootProject.file("THIRD_PARTY_NOTICES.md"))
    from(rootProject.file("vendor/stremio-core-kotlin/CORE_LICENSE.md")) { rename { "STREMIO_CORE_LICENSE.md" } }
    from(rootProject.file("vendor/stremio-core-kotlin/stremio-core-kotlin/LICENSE.md")) { rename { "STREMIO_BRIDGE_LICENSE.md" } }
    from(rootProject.file("vendor/stremio-core-kotlin/stremio-core-protobuf/LICENSE.md")) { rename { "STREMIO_PROTOBUF_LICENSE.md" } }
    from(rootProject.file("vendor/licenses/APACHE-2.0.txt"))
    from(rootProject.file("vendor/licenses/MANROPE-OFL.txt"))
    from(rootProject.file("vendor/media3-decoder-ffmpeg/FFMPEG-COPYING.LGPLv2.1")) { rename { "FFMPEG_LGPL-2.1.txt" } }
}
tasks.named("preBuild").configure { dependsOn(bundleThirdPartyNotices) }

// Retain the published 1.0.1 API/resources, rebuilding only its JNI for 16 KiB RELRO.
val graphicsPathOriginal by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
configurations.configureEach {
    if (name != graphicsPathOriginal.name) {
        exclude(group = "androidx.graphics", module = "graphics-path")
    }
}
val graphicsPathAar = layout.buildDirectory.file("generated/graphicsPath/graphics-path-1.0.1.aar")
val rebuildGraphicsPath by tasks.registering(Exec::class) {
    inputs.files(graphicsPathOriginal)
    inputs.dir(rootProject.file("vendor/androidx-graphics-path"))
    inputs.files(rootProject.files("scripts/rebuild-graphics-path.py", "scripts/android-clang.sh", "scripts/android-env.sh"))
    outputs.file(graphicsPathAar)
    outputs.file(layout.buildDirectory.file("generated/graphicsPath/graphics-path-1.0.1.provenance.json"))
    doFirst {
        commandLine("python3", rootProject.file("scripts/rebuild-graphics-path.py"),
            "--input-aar", graphicsPathOriginal.singleFile, "--output-aar", graphicsPathAar.get().asFile)
    }
}
dependencies {
    add(graphicsPathOriginal.name, "androidx.graphics:graphics-path:1.0.1@aar")
    implementation(files(graphicsPathAar).builtBy(rebuildGraphicsPath))
    // Original graphics-path 1.0.1 POM dependencies remain in the same graph.
    implementation("androidx.core:core:1.12.0")
    // A constraint preserves the original transitive minimum without making
    // Kotlin's plugin align JDK stdlib artifacts to a new direct request.
    constraints { implementation("org.jetbrains.kotlin:kotlin-stdlib:1.8.22") }
    implementation(project(":core-bridge"))
    implementation(project(":playback"))
    implementation(project(":ui-foundation"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation("androidx.compose.material:material-icons-core")
    implementation(libs.compose.tv)
    implementation(libs.activity.compose)
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation(platform(libs.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// Controlled native torrent journey: test-only sources and original media input.
android.sourceSets["androidTest"].java.srcDir(rootProject.file("test-support/torrent-journey/src"))
android.sourceSets["androidTest"].assets.srcDir(layout.buildDirectory.dir("generated/torrentJourneyAssets"))
val bundleTorrentJourneyAsset by tasks.registering(Sync::class) {
    from(rootProject.file("fixtures/media/test-pattern.mp4"))
    into(layout.buildDirectory.dir("generated/torrentJourneyAssets/torrent-journey"))
}
tasks.matching { it.name == "preDebugAndroidTestBuild" }.configureEach { dependsOn(bundleTorrentJourneyAsset) }
dependencies {
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("org.libtorrent4j:libtorrent4j:2.1.0-39")
}

// The television player overlay and the television shell are rendered and driven with remote keys on the JVM
// (PlayerTvOverlayTest, TvHomeFocusTest, TvNavigationTest, TvPersonSearchTest, TvProfilesTest; Robolectric), and so is the phone's
// touch player (PlayerPhoneControlsTest: PlayerPhoneLandscapeTest and PlayerPhonePortraitTest).
// Robolectric downloads its Android runtime jars itself: -Drobolectric.dependency.repo.url=<mirror> points it at a
// mirror, and -Dkleer.shots=<folder> makes the test save a PNG of each state it checks.
tasks.withType<Test>().configureEach {
    listOf("robolectric.dependency.repo.url", "kleer.shots", "kleer.liveSkips").forEach { key ->
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
    systemProperty("robolectric.pixelCopyRenderMode", "hardware")
    // Robolectric's native graphics have no Linux arm64 build; the rendered checks run on x86_64 and macOS hosts.
    if (System.getProperty("os.name").startsWith("Linux") && System.getProperty("os.arch") in setOf("aarch64", "arm64"))
        exclude("**/PlayerTvOverlayTest*", "**/PlayerPhone*Test*", "**/TvHomeFocusTest*", "**/TvNavigationTest*", "**/TvPersonSearchTest*", "**/TvProfilesTest*", "**/PhoneProfilesTest*",
            "**/PersistenceBannerTest*", "**/UpdateSheetLayoutTest*", "**/PhoneDetailTest*", "**/TvReviewFixesTest*", "**/TvIssueFixesTest*", "**/TvBackNavigationTest*", "**/PhoneIssueFixesTest*", "**/TvFeatureSeamsTest*", "**/PhoneFeatureSeamsTest*", "**/TvViewingStatsTest*", "**/PhoneViewingStatsTest*", "**/SimklSettingsCardTest*", "**/TvRatingsTest*", "**/PhoneRatingsTest*", "**/TvTrailerTest*", "**/PhoneTrailerTest*", "**/TvPinGateTest*", "**/PhonePinGateTest*", "**/TvHideWatchedTest*", "**/PhoneHideWatchedTest*", "**/TvSurpriseMeTest*", "**/PhoneSurpriseMeTest*", "**/TvRealDebridTest*", "**/PhoneDownloadsUiTest*", "**/TvFilmSeriesTest*", "**/PhoneFilmSeriesTest*", "**/TvHomeRowsTest*", "**/PhoneHomeRowsTest*", "**/TvHistoryRowsTest*", "**/PhoneHistoryRowsTest*", "**/TvUpcomingEpisodesTest*", "**/PhoneUpcomingEpisodesTest*", "**/TvPublicListsTest*", "**/PhonePublicListsTest*", "**/TvPlatformRequestTest*", "**/PhonePlatformRequestTest*", "**/SourcePreferencesSettingsTest*", "**/SoundTimingTvTest*", "**/SoundTimingPhoneTest*", "**/ClearerVoicesPhoneTest*", "**/ChaptersTvTest*", "**/ChaptersPhoneTest*", "**/SoundTimingPassthroughTest*")
}
