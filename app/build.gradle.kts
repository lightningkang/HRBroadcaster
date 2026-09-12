plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hrbroadcaster"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hrbroadcaster"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        create("release") {
            storeFile = file("release.keystore")
            storePassword = providers.gradleProperty("hrb.storePassword").getOrElse("")
            keyAlias = providers.gradleProperty("hrb.keyAlias").getOrElse("hrbroadcaster")
            keyPassword = providers.gradleProperty("hrb.keyPassword").getOrElse("")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (file("release.keystore").exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    buildFeatures {
        compose = false
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")

    // Samsung Health Sensor SDK - provides heart rate + inter-beat interval (IBI) on Galaxy Watch 4+
    // Download samsung-health-sensor-api.aar from Samsung Developer and place it in app/libs/
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))
}