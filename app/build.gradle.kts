plugins {
    id("com.android.application")
}

android {
    namespace = "com.eta.xiaobu.bridge"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.eta.xiaobu.bridge"
        minSdk = 34
        targetSdk = 37
        versionCode = 7
        versionName = "0.3.3"
    }
    buildTypes {
        debug { isMinifyEnabled = false }
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }
    packaging.resources.merges += "META-INF/xposed/*"
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.5.0")
    implementation("com.google.android.material:material:1.12.0")
}
