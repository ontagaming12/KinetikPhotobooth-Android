plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
val runNo = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
android {
    namespace = "id.kinetik.photobooth"
    compileSdk = 34
    defaultConfig { applicationId = "id.kinetik.photobooth"; minSdk = 29; targetSdk = 34; versionCode = runNo; versionName = "1.0.$runNo" }
    // Kunci tanda tangan tetap: semua build bisa dipasang di atas versi lama tanpa uninstall
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.documentfile:documentfile:1.0.1") }
