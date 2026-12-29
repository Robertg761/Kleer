plugins { alias(libs.plugins.android.library); alias(libs.plugins.kotlin.android) }
android {
    namespace = "app.kleer.core"
    compileSdk = 35
    // Standalone instrumentation APKs otherwise target minSdk (28) and can be rejected by Play Protect.
    testOptions.targetSdk = 35
    buildToolsVersion = "35.0.0"
    ndkVersion = "27.2.12479018"
    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/jniLibs"))
    packaging { jniLibs { keepDebugSymbols += "**/libstremio_core_kotlin.so" } }
}
val buildNative by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("bash", "scripts/build-native.sh")
    inputs.files(rootProject.fileTree("vendor/stremio-core-kotlin") {
        exclude("**/target/**", "**/.gradle/**", "**/build/**")
    })
    inputs.property("abis", System.getenv("KLEER_ABIS") ?: "arm64-v8a,armeabi-v7a,x86_64")
    outputs.dir(layout.buildDirectory.dir("generated/jniLibs"))
    // Cargo tracks native source/toolchain freshness; Gradle must not bypass its check.
    outputs.upToDateWhen { false }
}
tasks.named("preBuild").configure { dependsOn(buildNative) }
dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation(project(":playback"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation(kotlin("test"))
    androidTestImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.junit)
}

// Desktop JNI is supplemental execution evidence, never an Android instrumentation substitute.
tasks.withType<Test>().configureEach {
    val nativeHostLib = providers.gradleProperty("kleer.nativeHostLib")
    if (nativeHostLib.isPresent) {
        systemProperty("java.library.path", nativeHostLib.get())
        systemProperty("kleer.nativeHostTest", "true")
        // The core reads its account service URL at run time; AccountSyncIntegrationTest serves one here.
        environment("KLEER_API_URL", "http://127.0.0.1:18765/functions/v1/kleer/")
    }
}
