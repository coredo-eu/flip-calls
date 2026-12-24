plugins { id("com.android.application") }

android {
    // An encrypted list of dependencies in the signing block: different in every build, and F-Droid refuses it.
    dependenciesInfo { includeInApk = false; includeInBundle = false }
    namespace = "eu.coredo.flipcalls"
    compileSdk = 36
    defaultConfig {
        applicationId = "eu.coredo.flipcalls"
        minSdk = 31          // Notification.CallStyle extras, AudioManager.getCommunicationDevice
        targetSdk = 36
        versionCode = 31
        versionName = "1.0.1"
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
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            vcsInfo { include = false }   // no commit hash in the APK: the same source gives the same APK (F-Droid)
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
