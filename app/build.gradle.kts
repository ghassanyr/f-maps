plugins {
    id("com.android.application")
}

android {
    namespace = "app.fmaps"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.fmaps"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Personal use, installed by hand: the debug key is enough.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions.unitTests.all { it.testLogging.showStandardStreams = true }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
