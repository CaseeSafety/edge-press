plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.edgepress"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.edgepress"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.dynamicanimation:dynamicanimation:1.0.0")
    // Glass refraction / dispersion / specular rim (AGSL lens on API 33+). Ships prebuilt arm64-v8a .so files.
    implementation("com.github.QWEA0:liquidglass:v2.0.11")
}
