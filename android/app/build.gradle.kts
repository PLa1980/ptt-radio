plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "fi.ptt.radio"
    compileSdk = 35
    defaultConfig { applicationId = "fi.ptt.radio"; minSdk = 26; targetSdk = 34; versionCode = 8; versionName = "0.8"; ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("io.livekit:livekit-android:2.32.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
