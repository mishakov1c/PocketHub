plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "dev.mishakov.pockethub"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.mishakov.pockethub.release"
        minSdk = 26
        targetSdk = 36
        versionCode = 43
        versionName = "0.50.0-beta.27"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("boolean", "SYNC_LAB", "false")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
    }

    buildTypes.create("syncLab") {
        initWith(buildTypes.getByName("debug"))
        applicationIdSuffix = ".synclab"
        versionNameSuffix = "-sync-lab"
        matchingFallbacks += "debug"
        buildConfigField("boolean", "SYNC_LAB", "true")
    }
    testBuildType = if (providers.gradleProperty("syncLabEmulatorTests").orNull == "true") "syncLab" else "debug"

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    // CameraX's transitive Guava predates the fix; keep the normal OSV gate for all artifacts.
    constraints {
        implementation("com.google.guava:guava:33.8.0-android") {
            because("GHSA-xxph-c9ww-hj94 is fixed from 33.7.2-android")
        }
    }
    val cameraX = "1.6.2"
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    ksp("androidx.room:room-compiler:2.8.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
