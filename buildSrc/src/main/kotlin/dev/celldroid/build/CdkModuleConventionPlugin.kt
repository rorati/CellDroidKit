package dev.celldroid.build

import groovy.json.JsonOutput
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.api.tasks.bundling.Jar
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.nio.file.attribute.FileTime
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject

abstract class CdkModuleExtension : CdkSigningKeys() {
    abstract val id: Property<String>
    abstract val version: Property<String>
    abstract val versionCode: Property<Int>
    abstract val minApiVersion: Property<Int>
    abstract val maxApiVersion: Property<Int>
    abstract val entryClass: Property<String>
    abstract val displayNameKey: Property<String>
    abstract val descriptionKey: Property<String>
    abstract val iconName: Property<String>
    abstract val supportedExtensions: ListProperty<String>
    abstract val permissions: ListProperty<String>
    abstract val downloadBaseUrl: Property<String>
    abstract val includeInReleaseCatalog: Property<Boolean>
}

class CdkModuleConventionPlugin : Plugin<Project> {
    override fun apply(project: Project) = with(project) {
        val module = extensions.create("cdkModule", CdkModuleExtension::class.java).apply {
            minApiVersion.convention(1)
            maxApiVersion.convention(1)
            iconName.convention("extension")
            supportedExtensions.convention(emptyList())
            permissions.convention(emptyList())
            downloadBaseUrl.convention("https://github.com/rorati/celldroidkit-modules/releases/latest/download")
            includeInReleaseCatalog.convention(true)
            privateKeyPath.convention(defaultCdkKey())
        }
        val embed = configurations.create("cdkEmbed") {
            isCanBeResolved = true
            isCanBeConsumed = false
            attributes {
                attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
                attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
                attribute(
                    LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                    objects.named(LibraryElements::class.java, LibraryElements.JAR),
                )
            }
        }
        val root = rootDir
        val sdk = providers.provider { androidSdk(root) }
        val dex = tasks.register("compileCdkDex", CompileCdkDexTask::class.java) {
            group = "cdk"
            description = "Compila o módulo e as bibliotecas incorporadas em classes.dex."
            d8.fileProvider(sdk.map { it.sdkTool("build-tools", "35.0.0", "d8") })
            androidJar.fileProvider(sdk.map { it.sdkTool("platforms", "35", "android.jar", prefix = "android-") })
            embeddedJars.from(embed)
            outputDirectory.set(layout.buildDirectory.dir("cdk/dex"))
        }
        // O subprojeto fornece o plugin Kotlin JVM na versão definida pela raiz.
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            configurations.getByName("compileOnly").extendsFrom(embed)
            configurations.getByName("testImplementation").extendsFrom(embed)
            val jar = tasks.named("jar", Jar::class.java)
            dex.configure { moduleJar.set(jar.flatMap { it.archiveFile }) }
        }

        val archiveName = module.id.zip(module.version) { id, version ->
            require(listOf(id, version).all { it.isNotBlank() && '/' !in it && '\\' !in it }) {
                "Identificador ou versão inválida para o arquivo CDK."
            }
            "cdk/dist/$id-$version.cdk"
        }
        tasks.register("packageCdk", PackageCdkTask::class.java) {
            group = "cdk"
            description = "Empacota e assina o módulo CDK."
            metadata = module
            dexFile.set(dex.flatMap { it.outputDirectory.file("classes.dex") })
            translations.set(layout.projectDirectory.dir("src/main/resources/i18n"))
            archive.set(layout.buildDirectory.file(archiveName))
        }
        Unit
    }
}

private fun androidSdk(root: File): File {
    val properties = Properties()
    root.resolve("local.properties").takeIf { it.isFile }?.inputStream()?.use { properties.load(it) }
    val path = sequenceOf(properties.getProperty("sdk.dir"), System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"))
        .firstOrNull { !it.isNullOrBlank() }
        ?: throw GradleException("Configure sdk.dir em local.properties, ANDROID_HOME ou ANDROID_SDK_ROOT.")
    return root.resolve(path)
}

private fun File.sdkTool(folder: String, preferred: String, tool: String, prefix: String = ""): File {
    val directory = resolve(folder)
    val exact = directory.resolve("$prefix$preferred/$tool")
    if (exact.isFile) return exact
    val minimum = preferred.substringBefore('.').toInt()
    return directory.listFiles().orEmpty().mapNotNull { candidate ->
        if (!candidate.name.startsWith(prefix) || !candidate.resolve(tool).isFile) return@mapNotNull null
        val parts = candidate.name.removePrefix(prefix).split('.').map { it.toIntOrNull() ?: return@mapNotNull null }
        if (parts.first() < minimum) return@mapNotNull null
        candidate to parts
    }.maxWithOrNull(compareBy({ it.second[0] }, { it.second.getOrNull(1) ?: 0 }, { it.second.getOrNull(2) ?: 0 }))
        ?.first?.resolve(tool)
        ?: throw GradleException("Não foi encontrado $exact nem uma versão superior em $directory.")
}

@DisableCachingByDefault(because = "O executável d8 depende da instalação local do SDK.")
abstract class CompileCdkDexTask : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations
    @get:InputFile abstract val d8: RegularFileProperty
    @get:InputFile abstract val androidJar: RegularFileProperty
    @get:InputFile abstract val moduleJar: RegularFileProperty
    @get:Classpath abstract val embeddedJars: ConfigurableFileCollection
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun compile() {
        val output = outputDirectory.get().asFile
        check(output.deleteRecursively() && output.mkdirs()) { "Não foi possível preparar $output." }
        execOperations.exec {
            executable(d8.get().asFile)
            args("--release", "--min-api", "26", "--lib", androidJar.get().asFile, "--output", output)
            args(moduleJar.get().asFile)
            args(embeddedJars.files.sortedBy { it.name })
        }
        check(output.resolve("classes.dex").isFile && !output.resolve("classes2.dex").exists()) {
            "O módulo CDK deve gerar exatamente um arquivo classes.dex."
        }
    }
}

@UntrackedTask(because = "A assinatura usa chaves locais que não devem entrar no cache do Gradle.")
abstract class PackageCdkTask : DefaultTask() {
    @get:Internal lateinit var metadata: CdkModuleExtension
    @get:InputFile abstract val dexFile: RegularFileProperty
    @get:InputDirectory abstract val translations: DirectoryProperty
    @get:OutputFile abstract val archive: RegularFileProperty

    @TaskAction
    fun pack() {
        val files = sortedMapOf("classes.dex" to dexFile.get().asFile)
        translations.get().asFile.listFiles().orEmpty().filter { it.isFile && it.extension == "json" }
            .forEach { files["i18n/${it.name}"] = it }
        for (name in listOf("i18n/pt-BR.json", "i18n/en-US.json")) {
            check(name in files) { "Tradução obrigatória ausente no módulo ${metadata.id.get()}: $name" }
        }

        val manifest = with(metadata) {
            linkedMapOf(
                "id" to id.get(),
                "version" to version.get(),
                "versionCode" to versionCode.get(),
                "minApiVersion" to minApiVersion.get(),
                "maxApiVersion" to maxApiVersion.get(),
                "entryClass" to entryClass.get(),
                "displayNameKey" to displayNameKey.get(),
                "descriptionKey" to descriptionKey.get(),
                "iconName" to iconName.get(),
                "supportedExtensions" to supportedExtensions.get(),
                "permissions" to permissions.get(),
                "files" to files.mapValues { (_, file) -> file.cdkDigest() },
            )
        }
        val bytes = JsonOutput.toJson(manifest).toByteArray(Charsets.UTF_8)
        val signature = metadata.sign(bytes)
        val target = archive.get().asFile
        target.parentFile.mkdirs()
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            for (name in (files.keys + listOf("manifest.json", "manifest.sig")).sorted()) {
                val entry = ZipEntry(name)
                entry.lastModifiedTime = FileTime.fromMillis(315532800000L)
                zip.putNextEntry(entry)
                when (name) {
                    "manifest.json" -> zip.write(bytes)
                    "manifest.sig" -> zip.write(signature)
                    else -> files.getValue(name).inputStream().use { it.copyTo(zip) }
                }
                zip.closeEntry()
            }
        }
    }
}
