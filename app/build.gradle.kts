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
        versionCode = 2 // both are raised with each update, because the settings show them
        versionName = "1.1"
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
    // Draws the optional offline map.
    implementation("org.mapsforge:mapsforge-map-android:0.25.0")
    implementation("org.mapsforge:mapsforge-themes:0.25.0")
    testImplementation("junit:junit:4.13.2")
}
