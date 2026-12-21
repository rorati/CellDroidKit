package dev.celldroid.kit.data

import android.net.Uri
import dev.celldroid.core.crypto.KeyCapability
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.core.io.SingleFileOutputSink
import dev.celldroid.core.license.EdatCryptoEngine
import dev.celldroid.core.license.EdatEncryptOptions
import dev.celldroid.core.project.PkgFolderContentProfile
import dev.celldroid.core.self.SelfSignOptions
import dev.celldroid.core.self.SelfSignerEngine
import dev.celldroid.core.service.*
import dev.celldroid.core.sfo.*
import dev.celldroid.isokit.*
import dev.celldroid.kit.storage.SafOutputSink
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes

enum class Cfw2OfwIssue {
    MISSING_SFO, INVALID_TITLE_ID, MISSING_EBOOT, MISSING_LICENSE, MISSING_SIGNING_KEY,
    MISSING_EDAT_KEY, INVALID_UPDATE, ENCRYPTED_IMAGE, NO_UPDATE,
}

data class Cfw2OfwAuditReport(
    val titleId: String?,
    val targetTitleId: String?,
    val warnings: Set<Cfw2OfwIssue>,
    val blockers: Set<Cfw2OfwIssue>,
) {
    val missingKeys get() = Cfw2OfwIssue.MISSING_SIGNING_KEY in blockers || Cfw2OfwIssue.MISSING_EDAT_KEY in blockers
    val canConvert get() = blockers.isEmpty()
}

class Cfw2OfwBlockedException(val report: Cfw2OfwAuditReport) : IOException("ISO → PKG") {
    val missingKeys get() = report.missingKeys
}

internal class IsoToPkgBridgeDelegate(
    private val runtime: WorkspaceRuntime,
    private val userKeyVault: UserKeyVault? = null,
    private val beforeDigitalPack: ((File) -> Unit)? = null,
) {
    private val boot = "USRDIR/EBOOT.BIN"
    private val license = "LICDIR/LIC.DAT"

    private fun <T> staged(output: File, required: Long, action: (File) -> T): T {
        val parent = requireNotNull(output.absoluteFile.parentFile)
        runtime.ensureFreeSpace(parent, required + PACK_OVERHEAD_BYTES)
        val dir = Files.createTempDirectory(parent.toPath(), ".cdk-")
        fun attributes() = Files.readAttributes(dir, BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        val key = attributes().fileKey()
        if (key == null) {
            Files.delete(dir)
            throw IOException("ISO → PKG")
        }
        try {
            return action(dir.toFile())
        } finally {
            val current = attributes()
            if (current.isDirectory && current.fileKey() == key) {
                Files.walk(dir).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
                }
            }
        }
    }

    private fun bytesEntry(path: String, bytes: ByteArray) =
        PkgStreamEntry(path, bytes.size.toLong()) { bytes.inputStream() }

    private fun fileEntry(path: String, file: File) =
        PkgStreamEntry(path, file.length()) { Files.newInputStream(file.toPath(), NOFOLLOW_LINKS) }

    private fun rangeStream(size: Long, readRange: (Long, ByteArray, Int, Int) -> Unit) = object : InputStream() {
        private var position = 0L
        private val single = ByteArray(1)
        override fun read() = if (read(single) < 0) -1 else single[0].toInt() and 255
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (position == size) return -1
            val count = minOf(size - position, length.toLong()).toInt()
            readRange(position, buffer, offset, count)
            position += count
            return count
        }
    }

    private fun fallbackLicense(base: File): PkgStreamEntry? {
        val root = base.toPath()
        require(Files.isDirectory(root, NOFOLLOW_LINKS))
        var path = root
        for (segment in license.split('/')) {
            path = path.resolve(segment)
            if (Files.notExists(path, NOFOLLOW_LINKS)) return null
            require(!Files.isSymbolicLink(path))
        }
        require(Files.isRegularFile(path, NOFOLLOW_LINKS))
        val real = path.toRealPath()
        val parent = root.toRealPath()
        require(real != parent && real.startsWith(parent))
        return fileEntry(license, real.toFile())
    }

    private fun pack(
        entries: List<PkgStreamEntry>, output: File, contentId: String, tree: Uri?,
        listener: TaskProgressListener, token: CancellationToken,
    ): PackResult {
        if (tree == null) runtime.ensureFreeSpace(requireNotNull(output.absoluteFile.parentFile),
            entries.sumOf { it.size } + PACK_OVERHEAD_BYTES)
        val profile = if (entries.any { it.path == "USRDIR/ISO.BIN.ENC" }) PkgFolderContentProfile.CLASSIC_2
            else PkgFolderContentProfile.GAME_OR_APP_EXEC
        var local: SingleFileOutputSink? = null
        val sink = DeferredOutputSink {
            if (tree == null) SingleFileOutputSink(output, failIfExists = true).also { local = it }
            else SafOutputSink(runtime.requireContext(), tree, output.name)
        }
        val result = PkgPacker(runtime.engine(), governor = runtime.configuredGovernor()).packStreamEntriesToSink(
            entries, sink, PackOptions(contentId = contentId, useManifest = false, failIfOutputExists = true,
                contentType = profile.contentType, packageType = profile.defaultPackageType), listener, token,
        )
        return result.copy(outputFileIdentities = local?.writtenFileIdentities.orEmpty())
    }

    suspend fun buildClassic2PkgFromIso(
        source: File, outputFile: File, discKey16: ByteArray? = null, title: String, titleId: String, contentId: String,
        config: File? = null, icon0: ByteArray? = null, pic1: ByteArray? = null, safTreeUri: Uri? = null,
    ) = runtime.runGovernedTask("ISO → PKG", source.name, TaskStage.PACKING, outputPath = outputFile.path, source = "ISO Tools") { listener, token ->
        if (!source.extension.equals("enc", true)) require(discKey16?.size == 16)
        val doc = SfoTemplateFactory.createPreset(SfoPresetKind.CLASSIC_CON2, title, titleId)
        fun write(image: File) = pack(buildList {
            add(bytesEntry("PARAM.SFO", SfoWriter.write(doc)))
            add(fileEntry("USRDIR/ISO.BIN.ENC", image))
            config?.let { add(fileEntry("USRDIR/CONFIG", it)) }
            icon0?.let { add(bytesEntry("ICON0.PNG", it)) }
            pic1?.let { add(bytesEntry("PIC1.PNG", it)) }
        }, outputFile, contentId, safTreeUri, listener, token)
        IsoSplitFiles.openAuto(source).use { input ->
            if (source.extension.equals("enc", true)) {
                require(Ps2ClassicsEncEngine.inspectHeader(input).contentId == contentId)
                write(source)
            } else {
                staged(outputFile, input.size + input.size / 100) { dir ->
                    val image = File(dir, "ISO.BIN.ENC")
                    Ps2ClassicsEncEngine.encrypt(input, DeferredOutputSink {
                        SingleFileOutputSink(image, failIfExists = true)
                    }, requireNotNull(discKey16), contentId, listener, token)
                    write(image)
                }
            }
        }
    }

    private fun gameDir(folder: File) = File(folder, IsoKit.gameRoot).takeIf { it.isDirectory } ?: folder

    private fun document(folder: File): SfoDocument? {
        val file = File(folder, "PARAM.SFO")
        if (!file.isFile || file.length() !in 1L..1048576L) return null
        return try { SfoParser.parse(file.readBytes()) } catch (_: SfoFormatException) { null }
    }

    private fun targetId(id: String?): String? {
        if (id == null || id.length != 9 || !id.drop(4).all { it in '0'..'9' }) return null
        val prefix = when (id.take(4)) {
            "BLUS", "BCUS" -> "NPUB"
            "BLES", "BCES" -> "NPEB"
            "BLJM", "BLJS", "BCJS" -> "NPJB"
            "BLAS", "BCAS" -> "NPHB"
            else -> return null
        }
        return prefix + id.drop(4)
    }

    private fun audit(source: File, update: File?, keys: UserKeySet?, contentId: String? = null, resignEboot: Boolean = false): Cfw2OfwAuditReport {
        val blockers = mutableSetOf<Cfw2OfwIssue>()
        val warnings = mutableSetOf<Cfw2OfwIssue>()
        val info = if (source.isDirectory) null else IsoInspector(runtime.engine()).inspect(source)
        if (info?.isEncrypted == true) blockers += Cfw2OfwIssue.ENCRYPTED_IMAGE
        val root = gameDir(source)
        val doc = if (info != null) info.sfo else document(root)
        val id = doc?.getString("TITLE_ID")
        val target = targetId(id)
        if (doc == null) blockers += Cfw2OfwIssue.MISSING_SFO
        if (target == null) blockers += Cfw2OfwIssue.INVALID_TITLE_ID
        fun exists(path: String) = info?.entries?.any {
            !it.isDirectory && it.path == IsoKit.gameRoot + "/" + path && it.size > 0
        } ?: File(root, path).let { it.isFile && it.length() > 0 }
        if (!exists(boot)) blockers += Cfw2OfwIssue.MISSING_EBOOT
        if (!exists(license) && info?.hasLicDat != true && !(source.isDirectory && fallbackLicense(source) != null)) warnings += Cfw2OfwIssue.MISSING_LICENSE
        if (update == null) warnings += Cfw2OfwIssue.NO_UPDATE
        else {
            val updateId = try {
                if (update.isDirectory) document(gameDir(update))?.getString("TITLE_ID")
                else PkgArchive.open(update, runtime.engine()).use { pkg ->
                    val sfoItem = pkg.findItem("PARAM.SFO") ?: pkg.findItem("${IsoKit.gameRoot}/PARAM.SFO")
                    sfoItem?.let { SfoParser.parse(pkg.readItemBytes(it, 1048576L)).getString("TITLE_ID") }
                }
            } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null } catch (_: SfoFormatException) { null }
            if (updateId == null || updateId != id) blockers += Cfw2OfwIssue.INVALID_UPDATE
        }
        val capabilities = keys?.capabilities().orEmpty()
        if (resignEboot && KeyCapability.SIGN_SELF !in capabilities) blockers += Cfw2OfwIssue.MISSING_SIGNING_KEY
        val usable = if (contentId == null) KeyCapability.ENCRYPT_EDAT in capabilities
            else keys?.resolveContentKey(contentId)?.also { it.fill(0) } != null
        if (!usable) blockers += Cfw2OfwIssue.MISSING_EDAT_KEY
        return Cfw2OfwAuditReport(id, target, warnings, blockers)
    }

    suspend fun auditCfw2Ofw(sourceFolderOrIso: File, updateFolderOrPkg: File? = null, keyVault: UserKeyVault? = null, resignEboot: Boolean = false) =
        withContext(runtime.ioDispatcher) {
            val keys = (keyVault ?: userKeyVault)?.load()
            try { audit(sourceFolderOrIso, updateFolderOrPkg, keys, resignEboot = resignEboot) } finally { keys?.clear() }
        }

    suspend fun convertDiscToDigitalPkg(
        sourceFolderOrIso: File, outputFile: File, contentId: String, updateFolderOrPkg: File? = null,
        resignEboot: Boolean = false, keyVault: UserKeyVault? = null,
    ) = runtime.runGovernedTask("ISO → PKG", sourceFolderOrIso.name, TaskStage.PACKING, outputPath = outputFile.path, source = "ISO Tools") { listener, token ->
        val keys = (keyVault ?: userKeyVault)?.load()
        try {
            val report = audit(sourceFolderOrIso, updateFolderOrPkg, keys, contentId, resignEboot)
            if (!report.canConvert || keys == null) throw Cfw2OfwBlockedException(report)
            val target = requireNotNull(report.targetTitleId)
            val source = sourceFolderOrIso
            val update = updateFolderOrPkg
            staged(outputFile, 131072L) { stage ->
                val files = linkedMapOf<String, PkgStreamEntry>()
                fun overlay(folder: File) {
                    val root = gameDir(folder).absoluteFile.toPath()
                    require(!Files.isSymbolicLink(folder.toPath()) && !Files.isSymbolicLink(root))
                    Files.walk(root).use { paths ->
                        paths.forEach { path ->
                            token.throwIfCancelled()
                            require(!Files.isSymbolicLink(path))
                            if (Files.isRegularFile(path, NOFOLLOW_LINKS) && !path.startsWith(stage.toPath())) {
                                val name = root.relativize(path).toFile().invariantSeparatorsPath
                                files[name] = fileEntry(name, path.toFile())
                            }
                        }
                    }
                }
                fun materialize(entry: PkgStreamEntry, name: String): File {
                    val dest = File(stage, name)
                    entry.openStream().use { input ->
                        Files.newOutputStream(dest.toPath(), CREATE_NEW).use { output ->
                            val buffer = ByteArray(65536)
                            var remaining = entry.size
                            while (remaining > 0) {
                                token.throwIfCancelled()
                                val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                                if (n <= 0) throw java.io.EOFException()
                                output.write(buffer, 0, n)
                                remaining -= n
                            }
                        }
                    }
                    return dest
                }
                val image = if (source.isDirectory) null else IsoSplitFiles.openAuto(source)
                image.use { input ->
                    var fallback: PkgStreamEntry? = null
                    if (input == null) overlay(source) else {
                        val prefix = IsoKit.gameRoot + "/"
                        for (entry in IsoInspector(runtime.engine()).inspect(input).entries) {
                            token.throwIfCancelled()
                            if (entry.isDirectory || !(entry.path.startsWith(prefix) || entry.path == license)) continue
                            val path = entry.path.removePrefix(prefix)
                            val view = IsoEntryView(input, entry)
                            val item = PkgStreamEntry(path, entry.size) { rangeStream(entry.size, view::readFullyAt) }
                            if (entry.path == license) fallback = item else files[path] = item
                        }
                    }
                    val archive = update?.takeUnless { it.isDirectory }?.let { PkgArchive.open(it, runtime.engine()) }
                    archive.use { pkg ->
                        if (pkg != null) {
                            val prefix = IsoKit.gameRoot + "/"
                            val nested = pkg.items.any { it.path.startsWith(prefix) }
                            for (item in pkg.items) {
                                token.throwIfCancelled()
                                if (item.isDirectory || nested && !item.path.startsWith(prefix)) continue
                                val path = item.path.removePrefix(prefix)
                                files[path] = PkgStreamEntry(path, item.size) {
                                    rangeStream(item.size) { pos, buf, off, n -> pkg.readItemData(item, pos, buf, off, n) }
                                }
                            }
                        } else if (update != null) overlay(update)
                        val metadata = requireNotNull(files.remove("PARAM.SFO"))
                        require(metadata.size in 1L..1048576L)
                        val bytes = ByteArray(metadata.size.toInt())
                        metadata.openStream().use { java.io.DataInputStream(it).readFully(bytes) }
                        val sfo = SfoParser.parse(bytes)
                            .withString("TITLE_ID", target).withString("CATEGORY", "HG").withString("CONTENT_ID", contentId)
                        val lic = files.remove(license) ?: fallback ?: if (input == null) fallbackLicense(source) else null
                        val dat = if (lic != null) {
                            require(lic.size in 1L..65536L)
                            materialize(lic, "LIC.DAT")
                        } else File(stage, "LIC.DAT").also {
                            Files.write(it.toPath(), IsoSfbAndLicTools.generateLicDat(requireNotNull(report.titleId)), CREATE_NEW)
                        }
                        val edat = File(stage, "LIC.EDAT")
                        EdatCryptoEngine(runtime.configuredGovernor()).encrypt(dat, edat, keys, EdatEncryptOptions(contentId), listener, token)
                        files["LICDIR/LIC.EDAT"] = fileEntry("LICDIR/LIC.EDAT", edat)
                        if (resignEboot) {
                            val signed = File(stage, "EBOOT.BIN")
                            SelfSignerEngine(runtime.configuredGovernor()).resignSelf(materialize(files.getValue(boot), "original.bin"), signed, keys,
                                SelfSignOptions(contentId), listener, token)
                            files[boot] = fileEntry(boot, signed)
                        }
                        files["PARAM.SFO"] = bytesEntry("PARAM.SFO", SfoWriter.write(sfo))
                        beforeDigitalPack?.invoke(stage)
                        pack(files.values.toList(), outputFile, contentId, null, listener, token)
                    }
                }
            }
        } finally { keys?.clear() }
    }
}
