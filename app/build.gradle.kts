plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

android {
    namespace = "dev.narratr"
    compileSdk = 35
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "dev.narratr"
        minSdk = 29
        targetSdk = 35
        versionCode = 20
        versionName = "1.7.12"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    splits {
        abi {
            isEnable = providers.gradleProperty("splitApks").orNull == "true"
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

val bundledHexagonAssets = layout.projectDirectory.dir("src/main/hexagonAssets")
val hexagonClang = providers.gradleProperty("hexagonClang").orNull
if (hexagonClang == null) {
    android.sourceSets.getByName("main").assets.srcDir(bundledHexagonAssets)
} else {
    val sources = layout.projectDirectory.dir("src/main/cpp/hexagon")
    val assets = layout.buildDirectory.dir("generated/hexagon/assets")
    val module = assets.map { it.file("hexagon/libnarratr_waveform_skel.so") }
    val compiler = rootProject.file(hexagonClang)
    val compileHexagon = tasks.register<Exec>("compileHexagonWaveform") {
        inputs.files(compiler, sources.file("waveform_skel.c"), sources.file("waveform_rpc.h"))
        outputs.file(module)
        val binary = module.get().asFile
        doFirst { binary.parentFile.mkdirs() }
        commandLine(
            compiler.absolutePath, "--target=hexagon-unknown-none-elf", "-mcpu=hexagonv68",
            "-O3", "-ffreestanding", "-fPIC", "-fno-ident", "-fno-stack-protector", "-fuse-ld=lld",
            "-shared", "-nostdlib", "-Wl,--no-undefined,--strip-all,--build-id=none",
            sources.file("waveform_skel.c").asFile.absolutePath, "-o", binary.absolutePath,
        )
    }
    android.sourceSets.getByName("main").assets.srcDir(assets)
    tasks.named("preBuild") { dependsOn(compileHexagon) }
    tasks.register<Copy>("updateBundledHexagonModule") {
        dependsOn(compileHexagon)
        from(module)
        into(bundledHexagonAssets.dir("hexagon"))
        filePermissions { unix("644") }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    ksp("androidx.room:room-compiler:2.7.1")
    implementation("androidx.media3:media3-common:1.5.1")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.04.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
