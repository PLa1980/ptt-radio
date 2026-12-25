plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "fi.ptt.radio"
    compileSdk = 35
    defaultConfig { applicationId = "fi.ptt.radio"; minSdk = 26; targetSdk = 34; versionCode = 4; versionName = "0.4"; ndk { abiFilters += "arm64-v8a" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("io.livekit:livekit-android:2.32.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
