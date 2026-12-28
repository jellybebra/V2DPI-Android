plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "app.v2dpi.mobile"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "app.v2dpi.mobile"
        minSdk = 33
        targetSdk = 36
        ndk { abiFilters += "arm64-v8a" }
        versionCode = 18
        versionName = "0.1.17"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/engine"))
    packaging {
        jniLibs.useLegacyPackaging = true
        jniLibs.keepDebugSymbols += "**/libv2dpi.so"
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            // A Git worktree and a source ZIP must produce the same release metadata.
            vcsInfo.include = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
}
kotlin { jvmToolchain(21); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
}
val buildEngine by tasks.registering(Exec::class) {
    val directory = rootProject.projectDir
    workingDir = directory
    inputs.files(fileTree(directory.resolve("engine")) { include("*.go", "go.*", "payload/**") })
    inputs.file(directory.resolve("scripts/build-engine.sh"))
    outputs.dir(layout.buildDirectory.dir("generated/engine"))
    commandLine("sh", "scripts/build-engine.sh")
}
tasks.named("preBuild").configure { dependsOn(buildEngine) }
