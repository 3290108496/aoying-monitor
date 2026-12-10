plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreFilePath: String = System.getenv("KEYSTORE_FILE") ?: ""
val keystorePasswordVal: String = System.getenv("KEYSTORE_PASSWORD") ?: ""
val keyAliasVal: String = System.getenv("KEY_ALIAS") ?: ""
val keyPasswordVal: String = System.getenv("KEY_PASSWORD") ?: ""
val expectedCertSha256: String = System.getenv("EXPECTED_CERT_SHA256") ?: ""

android {
    namespace = "com.aoying.monitor"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.aoying.monitor"
        minSdk = 26
        targetSdk = 34
        versionCode = 34
        versionName = "1.6.5-admin"

        buildConfigField("String", "EXPECTED_CERT_SHA256", "\"$expectedCertSha256\"")
        // 管理员双引擎 A/B 对照内测版开启电脑同步桥接与传输标注；对外正式版务必改回 false
        buildConfigField("Boolean", "IS_ADMIN_BUILD", "true")
    }

    signingConfigs {
        if (keystoreFilePath.isNotEmpty() && file(keystoreFilePath).exists()) {
            create("release") {
                storeFile = file(keystoreFilePath)
                storePassword = keystorePasswordVal
                keyAlias = keyAliasVal
                keyPassword = keyPasswordVal
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.findByName("release")?.let {
                signingConfig = it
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
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
}
