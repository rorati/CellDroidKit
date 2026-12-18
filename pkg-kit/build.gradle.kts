plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

group = "dev.celldroid.kit"
version = "1.0.0"

android {
    namespace = "dev.celldroid.pkgkit"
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

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    // API pública do kit expõe os tipos do núcleo (PackOptions, PkgVirtualEntry, SfoDocument...).
    api(project(":core-pkg"))
    implementation(project(":native-crypto"))
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "pkg-kit"
            afterEvaluate {
                from(components["release"])
            }
        }
    }
}
