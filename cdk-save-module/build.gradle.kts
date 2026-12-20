import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm)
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
    id.set("save-tools")
    version.set("1.0.0")
    versionCode.set(1)
    minApiVersion.set(1)
    maxApiVersion.set(1)
    includeInReleaseCatalog.set(false)
    entryClass.set("dev.celldroid.savemodule.SaveToolsCdkModule")
    displayNameKey.set("module.name")
    descriptionKey.set("module.description")
    iconName.set("save")
    supportedExtensions.set(listOf("psv", "vmp", "vme", "mcr", "mcd", "vm1", "gme", "mcs", "vm2", "mc2", "psu", "max", "savepatch"))
    permissions.set(listOf("storage"))
}

dependencies {
    compileOnly(project(":module-api"))
    cdkEmbed(project(":save-kit")) { isTransitive = false }
    testImplementation(project(":save-kit"))
    testImplementation(libs.kotlinx.coroutines.test)

    testImplementation(project(":module-api"))
    testImplementation(project(":core-runtime"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.serialization.json)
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

val saveArchiveFile = layout.buildDirectory.file("cdk/dist/save-tools-1.0.0.cdk")

tasks.named<Test>("test") {
    if (cdkPrivateKeyFile.isFile) {
        dependsOn("packageCdk")
    }
    systemProperty("cdk.save.archive", saveArchiveFile.get().asFile.absolutePath)
    systemProperty("cdk.trusted.pubkey", cdkPublicKeyFile.absolutePath)
}
