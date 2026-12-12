plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "id.kinetik.photobooth"
    compileSdk = 34
    defaultConfig { applicationId = "id.kinetik.photobooth"; minSdk = 29; targetSdk = 34; versionCode = 1; versionName = "1.0" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.documentfile:documentfile:1.0.1") }
