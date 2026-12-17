// On-device test messenger for Flip Calls: posts call notifications in the shapes real messengers use and logs which
// button Flip Calls pressed (logcat tag FakeCaller). Never installed for daily use; driven by tools/flipcheck.sh.
plugins { id("com.android.application") }

android {
    namespace = "eu.coredo.flipcalls.testcaller"
    compileSdk = 36
    defaultConfig {
        applicationId = "eu.coredo.flipcalls.testcaller"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "1"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
