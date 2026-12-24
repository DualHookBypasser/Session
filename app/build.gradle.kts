plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    signingConfigs { getByName("debug") { storeFile = file("debug.p12"); storeType = "pkcs12"; storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android" } }
    namespace = "com.example.vault"
    compileSdk = 35
    defaultConfig { applicationId = "com.example.vault2"; minSdk = 28; targetSdk = 34; versionCode = 2; versionName = "2.0" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    listOf("camera2", "lifecycle").forEach { implementation("androidx.camera:camera-$it:1.3.4") }
}
