plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.dq.vpndlnarelay"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.dq.vpndlnarelay"
        minSdk = 33
        targetSdk = 37
        // CI passes the release version; local builds keep the defaults.
        versionCode = providers.gradleProperty("versionCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("versionName").orNull ?: "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Android only installs an update signed with the same key as the installed app. CI runners
    // make a new debug key every run, so CI signs with a permanent key from its secrets instead.
    // Without one (local builds, outside pull requests) the usual debug key is used.
    val signingStore = providers.environmentVariable("SIGNING_KEYSTORE").orNull?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (signingStore != null) {
            create("stable") {
                storeFile = signingStore
                storePassword = providers.environmentVariable("SIGNING_STORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("SIGNING_KEY_ALIAS").orNull ?: "relay"
                keyPassword = providers.environmentVariable("SIGNING_KEY_PASSWORD").orNull
                    ?: providers.environmentVariable("SIGNING_STORE_PASSWORD").get()
            }
        }
    }

    buildTypes {
        debug {
            if (signingStore != null) signingConfig = signingConfigs.getByName("stable")
        }
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}