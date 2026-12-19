plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.celldroid.isokit"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    api(project(":core-pkg"))
    implementation(project(":native-crypto"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.tukaani.xz)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
