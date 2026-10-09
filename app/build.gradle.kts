plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}
android {
    namespace = "app.kleer"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    ndkVersion = "27.2.12479018"
    defaultConfig {
        applicationId = "app.kleer"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += (System.getenv("KLEER_ABIS") ?: "arm64-v8a,armeabi-v7a,x86_64").split(",") }
    }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildTypes { release { isMinifyEnabled = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") } }
    packaging { jniLibs { useLegacyPackaging = false; keepDebugSymbols += "**/libstremio_core_kotlin.so" } }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/noticeAssets"))
}
val bundleThirdPartyNotices by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("generated/noticeAssets/third_party"))
    from(rootProject.file("THIRD_PARTY_NOTICES.md"))
    from(rootProject.file("vendor/stremio-core-kotlin/CORE_LICENSE.md")) { rename { "STREMIO_CORE_LICENSE.md" } }
    from(rootProject.file("vendor/stremio-core-kotlin/stremio-core-kotlin/LICENSE.md")) { rename { "STREMIO_BRIDGE_LICENSE.md" } }
    from(rootProject.file("vendor/stremio-core-kotlin/stremio-core-protobuf/LICENSE.md")) { rename { "STREMIO_PROTOBUF_LICENSE.md" } }
    from(rootProject.file("vendor/licenses/APACHE-2.0.txt"))
}
tasks.named("preBuild").configure { dependsOn(bundleThirdPartyNotices) }
dependencies {
    implementation(project(":core-bridge"))
    implementation(project(":playback"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.tv)
    implementation(libs.activity.compose)
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
