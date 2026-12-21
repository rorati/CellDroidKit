import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    id("dev.celldroid.cdk-module")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

cdkModule {
    id.set("downloads-updates")
    version.set("1.1.0")
    versionCode.set(4)
    minApiVersion.set(2)
    maxApiVersion.set(2)
    includeInReleaseCatalog.set(true)
    entryClass.set("dev.celldroid.downloads.DownloadsUpdatesCdkModule")
    displayNameKey.set("module.name")
    descriptionKey.set("module.description")
    iconName.set("download")
    supportedExtensions.set(listOf("pkglist", "urls"))
    permissions.set(listOf("storage", "network"))
}

dependencies {
    compileOnly(project(":module-api"))
    compileOnly(project(":core-pkg"))
    compileOnly(libs.kotlinx.coroutines.core)
    compileOnly(libs.kotlinx.serialization.json)

    testImplementation(project(":module-api"))
    testImplementation(project(":core-pkg"))
    testImplementation(project(":core-runtime"))
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}

val defaultCdkPrivateKey = file("${System.getProperty("user.home")}/.local/share/celldroidkit/signing/cdk_ed25519.pk8")
val cdkPrivateKeyFile = (findProperty("celldroid.cdk.privateKey") as String?)
    ?.takeIf { it.isNotBlank() }?.let(::file)
    ?: System.getenv("CELLDROID_CDK_PRIVATE_KEY")?.takeIf { it.isNotBlank() }?.let(::file)
    ?: defaultCdkPrivateKey

val defaultCdkPublicKey = file("${System.getProperty("user.home")}/.local/share/celldroidkit/signing/cdk_ed25519.pub")
val cdkPublicKeyFile = (findProperty("celldroid.cdk.publicKey") as String?)
    ?.takeIf { it.isNotBlank() }?.let(::file)
    ?: System.getenv("CELLDROID_CDK_PUBLIC_KEY")?.takeIf { it.isNotBlank() }?.let(::file)
    ?: defaultCdkPublicKey

val downloadsArchiveFile = layout.buildDirectory.file(
    cdkModule.version.map { ver -> "cdk/dist/downloads-updates-$ver.cdk" },
)

tasks.named<Test>("test") {
    if (cdkPrivateKeyFile.isFile) {
        dependsOn("packageCdk")
    }
    systemProperty("cdk.downloads.archive", downloadsArchiveFile.get().asFile.absolutePath)
    systemProperty("cdk.trusted.pubkey", cdkPublicKeyFile.absolutePath)
}
