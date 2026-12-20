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
    id.set("backup-center")
    version.set("1.0.2")
    versionCode.set(3)
    minApiVersion.set(2)
    maxApiVersion.set(2)
    includeInReleaseCatalog.set(true)
    entryClass.set("dev.celldroid.backupcenter.BackupCenterCdkModule")
    displayNameKey.set("module.name")
    descriptionKey.set("module.description")
    iconName.set("archive")
    supportedExtensions.set(listOf("cdkbak"))
    permissions.set(listOf("storage"))
}

dependencies {
    compileOnly(project(":module-api"))
    cdkEmbed(project(":save-kit")) { isTransitive = false }

    testImplementation(project(":save-kit"))
    testImplementation(project(":module-api"))
    testImplementation(project(":core-runtime"))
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

val backupArchiveFile = layout.buildDirectory.file("cdk/dist/backup-center-1.0.0.cdk")

tasks.named<Test>("test") {
    if (cdkPrivateKeyFile.isFile) {
        dependsOn("packageCdk")
    }
    systemProperty("cdk.backup.archive", backupArchiveFile.get().asFile.absolutePath)
    systemProperty("cdk.trusted.pubkey", cdkPublicKeyFile.absolutePath)
}
