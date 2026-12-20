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
    id.set("smoke-diagnostic")
    includeInReleaseCatalog.set(false)
    version.set("1.0.0")
    versionCode.set(1)
    minApiVersion.set(1)
    maxApiVersion.set(1)
    entryClass.set("dev.celldroid.smoke.SmokeTestModule")
    displayNameKey.set("module.name")
    descriptionKey.set("module.description")
    iconName.set("science")
    supportedExtensions.set(listOf("cdktest"))
    permissions.set(emptyList())
}

dependencies {
    compileOnly(project(":module-api"))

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

val smokeArchiveFile = layout.buildDirectory.file("cdk/dist/smoke-diagnostic-1.0.0.cdk")

tasks.named<Test>("test") {
    if (cdkPrivateKeyFile.isFile) {
        dependsOn("packageCdk")
    }
    systemProperty("cdk.smoke.archive", smokeArchiveFile.get().asFile.absolutePath)
    systemProperty("cdk.trusted.pubkey", cdkPublicKeyFile.absolutePath)
}
