plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "eg.mwri.imapbridge"
    compileSdk = 35
    defaultConfig {
        applicationId = "eg.mwri.imapbridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
}
