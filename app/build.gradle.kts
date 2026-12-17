plugins { id("com.android.application") }

android {
    namespace = "eu.coredo.flipcalls"
    compileSdk = 36
    defaultConfig {
        applicationId = "eu.coredo.flipcalls"
        minSdk = 31          // Notification.CallStyle extras, AudioManager.getCommunicationDevice
        targetSdk = 36
        versionCode = 25
        versionName = "0.12"
    }
    // Signed only when the keystore is provided (GitHub Actions secrets); no key in the repository.
    val keystore = System.getenv("FLIP_KEYSTORE")
    if (!keystore.isNullOrBlank()) {
        signingConfigs {
            create("own") {
                storeFile = file(keystore)
                storeType = "pkcs12"
                storePassword = System.getenv("FLIP_KEYSTORE_PASSWORD")
                keyAlias = "flip-calls"
                keyPassword = System.getenv("FLIP_KEYSTORE_PASSWORD")
            }
        }
        buildTypes { getByName("release") { signingConfig = signingConfigs.getByName("own") } }
    }
    buildTypes { getByName("release") { isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
