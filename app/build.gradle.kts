plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "com.b2ss.b2.opendvrip"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.b2ss.b2.opendvrip"
        minSdk = 29
        targetSdk = 36
        testInstrumentationRunner = "com.b2ss.b2.opendvrip.checks.UiChecks"
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":protocol"))
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation("junit:junit:4.13.2")
}
