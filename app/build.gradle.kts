import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

val appVersionCode = 31
val includeSaveTools = (findProperty("celldroid.includeSaveTools") as String?)?.toBooleanStrictOrNull() ?: true

android {
    namespace = "dev.celldroid.kit"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    val defaultCdkPubKeyFile = file("${System.getProperty("user.home")}/.local/share/celldroidkit/signing/cdk_ed25519.pub")
    val cdkPubKeyFile = (findProperty("celldroid.cdk.publicKey") as String?)
        ?.takeIf { it.isNotBlank() }?.let(::file)
        ?: System.getenv("CELLDROID_CDK_PUBLIC_KEY")?.takeIf { it.isNotBlank() }?.let(::file)
        ?: defaultCdkPubKeyFile
    val (cdkTrustedPubKeyHex, cdkPubKeyValidationError) =
        dev.celldroid.build.CdkReleasePubKeyValidator.inspectEd25519PubKey(cdkPubKeyFile)
    if (cdkPubKeyFile.isFile && cdkPubKeyValidationError != null) {
        logger.warn("Aviso: chave pública Ed25519 inválida (${cdkPubKeyValidationError})")
    }

    val defaultReleaseKeystore = file("${System.getProperty("user.home")}/.local/share/celldroidkit/signing/release.p12")
    val releaseStoreFile = (findProperty("celldroid.signing.storeFile") as String?)
        ?.takeIf { it.isNotBlank() }?.let(::file)
        ?: System.getenv("CELLDROID_SIGNING_STORE_FILE")?.takeIf { it.isNotBlank() }?.let(::file)
        ?: defaultReleaseKeystore
    val releaseStorePassword = (findProperty("celldroid.signing.storePassword") as String?)
        ?.takeIf { it.isNotBlank() }
        ?: System.getenv("CELLDROID_SIGNING_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: File(releaseStoreFile.parentFile, "release.pass").takeIf { it.isFile }?.readText()?.trim()
    val releaseKeyAlias = (findProperty("celldroid.signing.keyAlias") as String?)
        ?.takeIf { it.isNotBlank() }
        ?: System.getenv("CELLDROID_SIGNING_KEY_ALIAS")?.takeIf { it.isNotBlank() }
        ?: "celldroidkit"
    val releaseKeyPassword = (findProperty("celldroid.signing.keyPassword") as String?)
        ?.takeIf { it.isNotBlank() }
        ?: System.getenv("CELLDROID_SIGNING_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: releaseStorePassword

    defaultConfig {
        applicationId = "dev.celldroid.kit"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = "1.4.0"
        resourceConfigurations += listOf("pt-rBR", "en", "es")
        buildConfigField("Boolean", "INCLUDE_SAVE_TOOLS", includeSaveTools.toString())
        buildConfigField("String", "CDK_TRUSTED_PUBKEY_HEX", "\"$cdkTrustedPubKeyHex\"")
        if (providers.gradleProperty("celldroid.splitApks").orNull != "true") ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        vectorDrawables { useSupportLibrary = true }
    }

    if (providers.gradleProperty("celldroid.splitApks").orNull == "true") {
        splits.abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        if (releaseStoreFile.isFile && !releaseStorePassword.isNullOrEmpty()) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                storeType = "PKCS12"
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfigs.findByName("release")?.let { signingConfig = it }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    gradle.taskGraph.whenReady {
        val runningRelease = allTasks.any { task ->
            task.project == project && task.name.contains("Release")
        }
        if (runningRelease) {
            try {
                dev.celldroid.build.CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(
                    cdkPubKeyFile,
                    defaultCdkPubKeyFile.absolutePath,
                )
            } catch (e: IllegalStateException) {
                throw GradleException(e.message ?: "Chave pública Ed25519 inválida", e)
            }
            if (!releaseStoreFile.isFile || releaseStorePassword.isNullOrEmpty()) {
                throw GradleException(
                    "Assinatura release dedicada ausente: crie ${defaultReleaseKeystore.absolutePath} e release.pass " +
                        "ou informe -Pcelldroid.signing.storeFile / -Pcelldroid.signing.storePassword.",
                )
            }
        }
    }

    tasks.matching { it.name == "preReleaseBuild" }.configureEach {
        doFirst {
            try {
                dev.celldroid.build.CdkReleasePubKeyValidator.verifyReleaseCdkPubKeyOrThrow(
                    cdkPubKeyFile,
                    defaultCdkPubKeyFile.absolutePath,
                )
            } catch (e: IllegalStateException) {
                throw GradleException(e.message ?: "Chave pública Ed25519 inválida", e)
            }
        }
    }

    sourceSets {
        // Use the standard catalog when no local debug implementation is present.
        getByName("release").kotlin.srcDir("src/standardCatalog/kotlin")
        if (!file("src/debug/kotlin/dev/celldroid/kit/module/CatalogFactory.kt").isFile) {
            getByName("debug").kotlin.srcDir("src/standardCatalog/kotlin")
        }
        if (includeSaveTools) {
            getByName("main") {
                kotlin.srcDir("src/withSaveTools/kotlin")
                res.srcDir("src/withSaveTools/res")
            }
            getByName("test") {
                kotlin.srcDir("src/testWithSaveTools/kotlin")
            }
        } else {
            getByName("main") {
                kotlin.srcDir("src/withoutSaveTools/kotlin")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            excludes += "lib/x86/**"
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "DebugProbesKt.bin"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        disable += "FlowOperatorInvokedInComposition"
        disable += "RememberInComposition"
        disable += "NullSafeMutableLiveData"
        disable += "FrequentlyChangingValue"
    }
}

dependencies {
    implementation(project(":module-api"))
    implementation(project(":core-runtime"))
    implementation(project(":core-pkg"))
    if (includeSaveTools) {
        implementation(project(":save-kit"))
    }
    implementation(project(":native-crypto"))
    implementation(project(":iso-kit"))

    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.window.size)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.documentfile)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(files(rootProject.file("buildSrc/build/libs/buildSrc.jar")))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

val hostJniDir = project(":native-crypto").layout.buildDirectory.dir("host-jni")
val isLinuxHost = System.getProperty("os.name").lowercase().startsWith("linux")
val hasHostCompiler = listOf("/usr/bin/cc", "/usr/bin/gcc", "/usr/bin/clang").any { file(it).canExecute() }
val cdkPrivateKeyFile = (findProperty("celldroid.cdk.privateKey") as String?)
    ?.takeIf { it.isNotBlank() }?.let(::file)
    ?: System.getenv("CELLDROID_CDK_PRIVATE_KEY")?.takeIf { it.isNotBlank() }?.let(::file)
    ?: file("${System.getProperty("user.home")}/.local/share/celldroidkit/signing/cdk_ed25519.pk8")
val smokeCdkFile = rootProject.findProject(":cdk-smoke-module")?.layout?.buildDirectory?.file("cdk/dist/smoke-diagnostic-1.0.0.cdk")
val cdkReleaseDir = rootProject.layout.buildDirectory.dir("cdk-release")

tasks.withType<Test>().configureEach {
    if (isLinuxHost && hasHostCompiler) {
        dependsOn(":native-crypto:buildHostJni")
        systemProperty("java.library.path", hostJniDir.get().asFile.absolutePath)
        jvmArgs("-Xcheck:jni")
    }
    if (cdkPrivateKeyFile.isFile) {
        if (smokeCdkFile != null) dependsOn(":cdk-smoke-module:packageCdk")
        dependsOn(":assembleCdkRelease")
    }
    smokeCdkFile?.let { systemProperty("cdk.smoke.archive", it.get().asFile.absolutePath) }
    systemProperty("cdk.release.dir", cdkReleaseDir.get().asFile.absolutePath)
}
