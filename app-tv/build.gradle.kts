plugins {
    id("com.android.application")
}

android {
    namespace = "com.linktv.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.linktv.tv"
        minSdk = 23
        targetSdk = 31
        versionCode = 1
        versionName = "0.1.0"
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
}
