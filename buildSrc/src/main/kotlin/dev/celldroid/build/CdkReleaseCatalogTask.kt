package dev.celldroid.build

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import java.io.File
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.zip.ZipFile
import javax.inject.Inject

internal fun Project.defaultCdkKey() = rootProject.layout.projectDirectory.file(
    providers.gradleProperty("celldroid.cdk.privateKey")
        .orElse(providers.environmentVariable("CELLDROID_CDK_PRIVATE_KEY"))
        .orElse("${System.getProperty("user.home")}/.local/share/celldroidkit/signing/cdk_ed25519.pk8"),
)

abstract class CdkSigningKeys {
    abstract val privateKeyPath: RegularFileProperty
    abstract val publicKeyPath: RegularFileProperty

    internal fun sign(document: ByteArray): ByteArray {
        val privateFile = privateKeyPath.get().asFile
        val publicFile = publicKeyPath.orNull?.asFile ?: privateFile.resolveSibling("${privateFile.nameWithoutExtension}.pub")
        return signCdk(document, privateFile, publicFile)
    }
}

internal fun signCdk(document: ByteArray, privateFile: File, publicFile: File): ByteArray {
    if (!privateFile.isFile) {
        throw GradleException("Chave privada CDK ausente em $privateFile. Configure privateKeyPath, " +
            "-Pcelldroid.cdk.privateKey ou CELLDROID_CDK_PRIVATE_KEY.")
    }
    if (!publicFile.isFile) {
        throw GradleException("Chave pública CDK ausente em $publicFile. Configure publicKeyPath.")
    }

    val factory = KeyFactory.getInstance("Ed25519")
    val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(privateFile.readKey("PRIVATE KEY")))
    val publicKey = factory.generatePublic(X509EncodedKeySpec(publicFile.readKey("PUBLIC KEY")))
    val signer = Signature.getInstance("Ed25519")
    signer.initSign(privateKey)
    signer.update(document)
    val signature = signer.sign()
    signer.initVerify(publicKey)
    signer.update(document)
    check(signer.verify(signature)) { "As chaves CDK privada e pública não formam um par Ed25519." }

    // O SPKI de Ed25519 termina nos 32 bytes da chave pública comprimida.
    val spki = publicKey.encoded
    val rawKey = spki.copyOfRange(spki.size - 32, spki.size)
    val keyId = MessageDigest.getInstance("SHA-256").digest(rawKey).copyOf(4)
    return "CDKS".toByteArray(Charsets.US_ASCII) + keyId + signature
}

private fun File.readKey(label: String): ByteArray {
    val bytes = readBytes()
    if (bytes.firstOrNull() == 0x30.toByte()) return bytes // DER
    val pem = bytes.toString(Charsets.US_ASCII).trim()
    return Base64.getMimeDecoder().decode(pem.removePrefix("-----BEGIN $label-----").removeSuffix("-----END $label-----"))
}

internal fun File.cdkDigest(): Map<String, Any> {
    val digest = MessageDigest.getInstance("SHA-256")
    val size = DigestInputStream(inputStream(), digest).use { it.copyTo(OutputStream.nullOutputStream()) }
    return linkedMapOf("sha256" to HexFormat.of().formatHex(digest.digest()), "sizeBytes" to size)
}

class CdkReleasePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        require(project == project.rootProject) { "Aplique dev.celldroid.cdk-release somente na raiz." }
        val keys = project.extensions.create("cdkRelease", CdkSigningKeys::class.java)
        keys.privateKeyPath.convention(project.defaultCdkKey())
        val release = project.tasks.register("assembleCdkRelease", CdkReleaseCatalogTask::class.java) {
            group = "cdk"
            description = "Reúne os módulos CDK e assina o catálogo de distribuição."
            signing = keys
            destination.set(project.layout.buildDirectory.dir("cdk-release"))
        }
        var firstModule = true
        project.subprojects.forEach { child ->
            child.pluginManager.withPlugin("dev.celldroid.cdk-module") {
                val module = child.extensions.getByType(CdkModuleExtension::class.java)
                val registerInRelease = {
                    if (module.includeInReleaseCatalog.get()) {
                        if (firstModule) {
                            keys.privateKeyPath.convention(module.privateKeyPath)
                            keys.publicKeyPath.convention(module.publicKeyPath)
                            firstModule = false
                        }
                        val pack = child.tasks.named("packageCdk", PackageCdkTask::class.java)
                        release.configure {
                            archives.from(pack.flatMap { it.archive })
                            baseUrls.putAll(module.id.zip(module.downloadBaseUrl) { id, url -> mapOf(id to url) })
                        }
                    }
                }
                if (child.state.executed) {
                    registerInRelease()
                } else {
                    child.afterEvaluate { registerInRelease() }
                }
            }
        }
    }
}

@UntrackedTask(because = "O catálogo contém o instante da publicação e usa chaves locais.")
abstract class CdkReleaseCatalogTask : DefaultTask() {
    @get:Inject abstract val fileSystem: FileSystemOperations
    @get:Internal lateinit var signing: CdkSigningKeys
    @get:InputFiles abstract val archives: ConfigurableFileCollection
    @get:Input abstract val baseUrls: MapProperty<String, String>
    @get:OutputDirectory abstract val destination: DirectoryProperty

    @TaskAction
    fun assemble() {
        val modules = archives.files.map { catalogEntry(it) }.sortedBy { it["id"] as String }
        check(modules.map { it["id"] }.distinct().size == modules.size) { "Há identificadores CDK duplicados." }
        val catalog = linkedMapOf(
            "schemaVersion" to 1,
            "generatedAtEpochSec" to Instant.now().epochSecond,
            "modules" to modules,
        )
        val bytes = JsonOutput.toJson(catalog).toByteArray(Charsets.UTF_8)
        val signature = signing.sign(bytes)
        val output = destination.get().asFile
        fileSystem.sync {
            from(archives)
            into(output)
        }
        output.resolve("catalog.json").writeBytes(bytes)
        output.resolve("catalog.sig").writeBytes(signature)
    }

    private fun catalogEntry(archive: File): Map<String, Any> {
        val manifest = ZipFile(archive).use { zip ->
            val entry = checkNotNull(zip.getEntry("manifest.json")) { "Manifesto ausente em $archive." }
            zip.getInputStream(entry).use { JsonSlurper().parse(it, "UTF-8") as Map<*, *> }
        }
        val fields = listOf(
            "id", "version", "versionCode", "minApiVersion", "maxApiVersion",
            "displayNameKey", "descriptionKey", "iconName", "supportedExtensions",
        )
        val result = fields.associateWithTo(linkedMapOf()) { field ->
            checkNotNull(manifest[field]) { "Campo $field ausente em $archive." }
        }
        val labels = linkedMapOf<String, Map<String, String>>()
        ZipFile(archive).use { zip ->
            for (locale in listOf("pt-BR", "en-US", "es", "es-ES")) {
                val entry = zip.getEntry("i18n/$locale.json") ?: continue
                val strings = zip.getInputStream(entry).use { JsonSlurper().parse(it, "UTF-8") as Map<*, *> }
                labels[locale] = mapOf(
                    "title" to (strings[manifest["displayNameKey"]] as String),
                    "description" to (strings[manifest["descriptionKey"]] as String),
                    "notes" to (strings["module.changelog"] as? String).orEmpty(),
                )
            }
        }
        result["labels"] = labels
        val base = baseUrls.get().getValue(result.getValue("id") as String).trimEnd('/')
        result["downloadUrl"] = "$base/${archive.name}"
        result.putAll(archive.cdkDigest())
        return result
    }
}
