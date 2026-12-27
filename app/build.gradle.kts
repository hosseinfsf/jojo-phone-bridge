plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "ir.nixo.jojophonebridge"
    compileSdk = 35
    defaultConfig { applicationId = "ir.nixo.jojophonebridge"; minSdk = 26; targetSdk = 35; versionCode = 6; versionName = "0.2.3" }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
}
