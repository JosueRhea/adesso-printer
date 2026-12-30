plugins { id("com.android.application") }
android {
    namespace = "com.btprinter.sample"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.btprinter.sample"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
}
dependencies { implementation(project(":btprinter")) }
