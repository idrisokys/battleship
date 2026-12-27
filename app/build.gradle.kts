plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.hue.tv"
    compileSdk = 34
    defaultConfig { applicationId = "github.idrisokys.hueswitch"; minSdk = 29; targetSdk = 34; versionCode = 4; versionName = "2.2" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }

    // Tüm uygulamalarda ortak sabit anahtar: her sürüm eskisinin üstüne kurulur
    signingConfigs {
        create("sabit") {
            storeFile = file("sabit.keystore")
            storePassword = "webdav123"
            keyAlias = "webdav"
            keyPassword = "webdav123"
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.getByName("sabit") }
        debug { signingConfig = signingConfigs.getByName("sabit") }
    }
}
