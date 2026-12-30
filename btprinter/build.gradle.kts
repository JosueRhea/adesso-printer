plugins { id("com.android.library") }
android {
    namespace = "com.btprinter"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
}
dependencies { testImplementation("junit:junit:4.13.2") }
