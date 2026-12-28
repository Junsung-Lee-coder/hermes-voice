plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// UI fixture builds only (`-Phv.uiFixture=true`): a separately installed copy with its own application
// id, whose instrumentation tests render the production composables in a plain test activity. The app
// itself is never built with it.
val uiFixture = providers.gradleProperty("hv.uiFixture").orNull == "true"

android {
    namespace = "com.rumi.hermesvoice.phone"
    compileSdk = 35
    sourceSets["main"].java.srcDir("../android-shared/src/main/kotlin")
    sourceSets["androidTest"].java.srcDir("../android-shared/src/androidTest/kotlin")

    defaultConfig {
        // Wear Data Layer delivery is package-scoped: the Watch APK uses the same applicationId.
        // Distinct from the Recorder MVP's id, so both can be installed side by side.
        applicationId = "com.rumi.hermesvoice"
        minSdk = 29
        targetSdk = 35
        versionCode = 100
        versionName = "0.1.75-live-dev"
        testInstrumentationRunner = "com.rumi.hermesvoice.lab.HvTestRunner"
        buildConfigField("boolean", "LIVE_PROFILE_DEV", "false")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            if (uiFixture) applicationIdSuffix = ".uifixture"
            buildConfigField("boolean", "LIVE_PROFILE_DEV",
                (providers.gradleProperty("hv.liveProfileContext").orNull == "true").toString())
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
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.10"
    }
}

dependencies {
    implementation(project(":core"))
    // Maintained WebRTC SDK; BSD-3-Clause, Android minSdk 21, ARM/x86 ABIs. No native dependency in core.
    implementation("io.github.webrtc-sdk:android:144.7559.15")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("com.google.android.gms:play-services-wearable:18.2.0")

    androidTestImplementation(platform("androidx.compose:compose-bom:2024.06.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    if (uiFixture) debugImplementation("androidx.compose.ui:ui-test-manifest")
}
