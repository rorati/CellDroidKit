package dev.celldroid.isokit

import dev.celldroid.core.crypto.JvmPkgCryptoEngine
import dev.celldroid.core.crypto.PkgCryptoEngine
import dev.celldroid.core.io.SeekableByteSource
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskProgressListener
import dev.celldroid.core.service.TaskStage
import dev.celldroid.core.sfo.SfoParser
import java.io.ByteArrayOutputStream
import java.io.File

/** Inspeção O(1) de imagens ISO (ECMA-119 + Joliet, Setor 0/1, SFO e mídias). */
class IsoInspector(private val engine: PkgCryptoEngine = JvmPkgCryptoEngine()) {
    fun inspect(file: File, key16: ByteArray? = null, listener: TaskProgressListener? = null): IsoInspection {
        IsoSplitFiles.openAuto(file).use { source ->
            val partCount = (source as? MultiPartIsoSource)?.parts?.size ?: 1
            return inspect(source, key16, partCountOverride = partCount, listener = listener)
        }
    }

    fun inspect(
        source: SeekableByteSource,
        key16: ByteArray? = null,
        partCountOverride: Int? = null,
        regionTableOverride: IsoRegionTable? = null,
        listener: TaskProgressListener? = null,
    ): IsoInspection {
        require(key16 == null || key16.size == 16) { "Chave externa AES-128 deve ter 16 bytes." }
        val totalSize = source.size
        require(totalSize >= 17L * ISO_SECTOR_SIZE) { "Arquivo muito curto para ser imagem ISO ($totalSize bytes)." }
        listener?.onProgress(TaskProgress(TaskStage.INSPECTING, 0, 4, "descritores"))

        val totalSectors = totalSize / ISO_SECTOR_SIZE
        val sector0 = source.readBytesAt(0L, ISO_SECTOR_SIZE)
        val sector1 = source.readBytesAt(ISO_SECTOR_SIZE.toLong(), ISO_SECTOR_SIZE)
        val regionTable = regionTableOverride ?: IsoRegionTable.parse(sector0, totalSectors)

        val discIdRaw = sector1.copyOfRange(0x10, 0x30)
            .toString(Charsets.US_ASCII)
            .replace('\u0000', ' ')
            .trim()

        var pvdVolumeId = ""
        var pvdRootRec: RawDirRecord? = null
        var svdVolumeId: String? = null
        var svdRootRec: RawDirRecord? = null

        for (lba in 16L until minOf(totalSectors, 64L)) {
            val sec = readSectors(source, lba, 1, regionTable, key16)
            if (!matchesCd001(sec)) break
            when (sec[0].toInt() and 0xFF) {
                1 -> if (pvdRootRec == null) {
                    pvdVolumeId = String(sec, 40, 32, Charsets.US_ASCII).replace('\u0000', ' ').trim()
                    pvdRootRec = parseDirRecord(sec, 156, joliet = false)
                }
                2 -> if (isJolietEscape(sec)) {
                    svdVolumeId = decodeUtf16Be(sec, 40, 32).replace('\u0000', ' ').trim()
                    svdRootRec = parseDirRecord(sec, 156, joliet = true)
                }
                255 -> break
            }
        }

        val useJoliet = svdRootRec != null
        val rootRec = svdRootRec ?: pvdRootRec
            ?: throw IllegalArgumentException("Descritor de volume primário ECMA-119 não encontrado na ISO.")
        listener?.onProgress(TaskProgress(TaskStage.INSPECTING, 1, 4, "árvore de arquivos"))

        val entries = readTree(source, rootRec, useJoliet, regionTable, key16, totalSectors)
        listener?.onProgress(TaskProgress(TaskStage.INSPECTING, 2, 4, "PARAM.SFO"))

        val sfoEntry = findEntry(entries, DISC_SFO_PATH) ?: findEntry(entries, "PARAM.SFO")
        val sfoBytes = sfoEntry?.let { entry ->
            if (entry.size in 1L..MAX_SFO_BYTES && canReadEntry(entry, regionTable, key16)) {
                runCatching { readEntryBytes(source, entry, regionTable, key16, MAX_SFO_BYTES) }.getOrNull()
            } else null
        }
        val sfo = sfoBytes?.let { runCatching { SfoParser.parse(it) }.getOrNull() }

        listener?.onProgress(TaskProgress(TaskStage.INSPECTING, 3, 4, "mídias"))
        val iconEntry = findEntry(entries, DISC_ICON_PATH) ?: findEntry(entries, "ICON0.PNG")
        val iconBytes = iconEntry?.let { entry ->
            if (entry.size in 1L..MAX_MEDIA_BYTES && canReadEntry(entry, regionTable, key16)) {
                runCatching { readEntryBytes(source, entry, regionTable, key16, MAX_MEDIA_BYTES) }.getOrNull()
            } else null
        }

        val pic1Entry = findEntry(entries, DISC_PIC1_PATH) ?: findEntry(entries, "PIC1.PNG")
        val pic1Bytes = pic1Entry?.let { entry ->
            if (entry.size in 1L..MAX_MEDIA_BYTES && canReadEntry(entry, regionTable, key16)) {
                runCatching { readEntryBytes(source, entry, regionTable, key16, MAX_MEDIA_BYTES) }.getOrNull()
            } else null
        }

        val volumeId = (svdVolumeId?.takeIf { it.isNotEmpty() } ?: pvdVolumeId)
        val discId = discIdRaw.ifEmpty { sfo?.titleId.orEmpty() }
        val partCount = partCountOverride ?: (source as? MultiPartIsoSource)?.parts?.size ?: 1
        listener?.onProgress(TaskProgress(TaskStage.INSPECTING, 4, 4, "concluído"))

        fun metadata(path: String): ByteArray? {
            val e = findEntry(entries, path) ?: return null
            if (e.size !in 1L..65536 || !canReadEntry(e, regionTable, key16)) return null
            return runCatching { readEntryBytes(source, e, regionTable, key16, 65536) }.getOrNull()
        }
        val boot = metadata("SYSTEM.CNF")?.decodeToString()?.lineSequence()?.firstOrNull {
            it.substringBefore('=').trim().uppercase() in setOf("BOOT", "BOOT2") && '=' in it
        }
        val serial = boot?.substringAfter('=')?.substringAfterLast(':')?.substringAfterLast(92.toChar())
            ?.substringAfterLast('/')?.substringBefore(';')?.trim()?.uppercase()
            ?.replace("_", "")?.replace(".", "")?.takeIf { it.length == 9 && it.all(Char::isLetterOrDigit) }
        return IsoInspection(
            systemCnfSerial = serial,
            isoPlatformHint = when {
                boot != null && boot.trimStart().startsWith("BOOT2", true) -> IsoPlatformHint.CLASSIC_2
                boot != null -> IsoPlatformHint.CLASSIC_1
                sfoEntry != null || findEntry(entries, DISC_SFB_PATH) != null -> IsoPlatformHint.NATIVE
                else -> IsoPlatformHint.UNKNOWN
            },
            sfbInfo = metadata(DISC_SFB_PATH)?.let { runCatching { IsoSfbAndLicTools.parseSfb(it) }.getOrNull() },
            volumeId = volumeId,
            discId = discId,
            totalSize = totalSize,
            sectorCount = totalSectors,
            partCount = partCount,
            hasJoliet = useJoliet,
            isEncrypted = regionTable.isEncryptedImage,
            encryptedRegionCount = regionTable.encryptedRanges.size,
            sfo = sfo,
            sfoBytes = sfoBytes,
            icon0 = iconBytes,
            pic1 = pic1Bytes,
            entries = entries,
        )
    }

    internal fun findEntry(entries: List<IsoEntry>, path: String): IsoEntry? =
        entries.firstOrNull { !it.isDirectory && it.path.equals(path, ignoreCase = true) }

    internal fun canReadEntry(entry: IsoEntry, table: IsoRegionTable, key16: ByteArray?): Boolean {
        if (key16 != null || !table.isEncryptedImage) return true
        return entry.extents.none { ext ->
            val sectors = (ext.byteLength + ISO_SECTOR_SIZE - 1L) / ISO_SECTOR_SIZE
            (0L until sectors).any { off -> table.isSectorEncrypted(ext.startLba + off) }
        }
    }

    internal fun readEntryBytes(
        source: SeekableByteSource,
        entry: IsoEntry,
        table: IsoRegionTable,
        key16: ByteArray?,
        maxBytes: Int,
    ): ByteArray {
        require(entry.size <= maxBytes) { "Entrada excede limite em memória (${entry.size} > $maxBytes)" }
        val out = ByteArrayOutputStream(entry.size.toInt())
        for (ext in entry.extents) {
            if (ext.byteLength <= 0L) continue
            val sectors = ((ext.byteLength + ISO_SECTOR_SIZE - 1L) / ISO_SECTOR_SIZE).toInt()
            val secBytes = readSectors(source, ext.startLba, sectors, table, key16)
            out.write(secBytes, 0, minOf(ext.byteLength.toInt(), secBytes.size))
        }
        return out.toByteArray()
    }

    internal fun readSectors(
        source: SeekableByteSource,
        startLba: Long,
        sectorCount: Int,
        table: IsoRegionTable,
        key16: ByteArray?,
    ): ByteArray {
        if (sectorCount <= 0) return ByteArray(0)
        val buf = source.readBytesAt(startLba * ISO_SECTOR_SIZE, sectorCount * ISO_SECTOR_SIZE)
        if (!table.isEncryptedImage) return buf
        var idx = 0
        while (idx < sectorCount) {
            val lba = startLba + idx
            if (!table.isSectorEncrypted(lba)) {
                idx++
                continue
            }
            var run = 1
            while (idx + run < sectorCount && table.isSectorEncrypted(startLba + idx + run)) {
                run++
            }
            val key = key16 ?: throw IllegalStateException(
                "Setor $lba criptografado: forneça uma chave externa de 16 bytes (.dkey).",
            )
            engine.aes128CbcSectors(key, lba, buf, idx * ISO_SECTOR_SIZE, run, encrypt = false, threads = 1)
            idx += run
        }
        return buf
    }

    private fun readTree(
        source: SeekableByteSource,
        root: RawDirRecord,
        joliet: Boolean,
        table: IsoRegionTable,
        key16: ByteArray?,
        totalSectors: Long,
    ): List<IsoEntry> {
        val out = ArrayList<IsoEntry>()
        val queue = ArrayDeque<Pair<String, RawDirRecord>>()
        val visitedDirLbas = HashSet<Long>()
        queue += "" to root

        while (queue.isNotEmpty()) {
            val (prefix, dirRec) = queue.removeFirst()
            if (!visitedDirLbas.add(dirRec.extentLba)) continue
            val sectorCount = ((dirRec.dataLen + ISO_SECTOR_SIZE - 1L) / ISO_SECTOR_SIZE).toInt()
                .coerceAtLeast(1)
            if (dirRec.extentLba + sectorCount > totalSectors || sectorCount > 4096) continue
            val rawDir = readSectors(source, dirRec.extentLba, sectorCount, table, key16)
            val records = parseDirectoryRecords(rawDir, dirRec.dataLen.toInt().coerceAtMost(rawDir.size), joliet)

            var pendingPath: String? = null
            val pendingExtents = ArrayList<IsoExtent>()
            var pendingSize = 0L

            fun flushPendingFile() {
                val p = pendingPath ?: return
                out += IsoEntry(p, isDirectory = false, size = pendingSize, extents = pendingExtents.toList())
                pendingPath = null
                pendingExtents.clear()
                pendingSize = 0L
            }

            for (rec in records) {
                val cleanName = sanitizeIsoName(rec.name) ?: continue
                val fullPath = if (prefix.isEmpty()) cleanName else "$prefix/$cleanName"
                if (rec.isDirectory) {
                    flushPendingFile()
                    out += IsoEntry(fullPath, isDirectory = true, size = 0L, extents = emptyList())
                    queue += fullPath to rec
                } else {
                    if (pendingPath != null && pendingPath != fullPath) {
                        flushPendingFile()
                    }
                    pendingPath = fullPath
                    pendingExtents += IsoExtent(rec.extentLba, rec.dataLen)
                    pendingSize += rec.dataLen
                    if (!rec.hasMoreExtents) {
                        flushPendingFile()
                    }
                }
            }
            flushPendingFile()
        }
        return out
    }

    private fun parseDirectoryRecords(raw: ByteArray, limit: Int, joliet: Boolean): List<RawDirRecord> {
        val out = ArrayList<RawDirRecord>()
        var offset = 0
        while (offset < limit) {
            val len = raw[offset].toInt() and 0xFF
            if (len == 0) {
                val nextSector = ((offset / ISO_SECTOR_SIZE) + 1) * ISO_SECTOR_SIZE
                offset = nextSector
                continue
            }
            if (len < 34 || offset + len > limit) break
            parseDirRecord(raw, offset, joliet)?.let { out += it }
            offset += len
        }
        return out
    }

    private fun parseDirRecord(raw: ByteArray, offset: Int, joliet: Boolean): RawDirRecord? {
        if (offset + 34 > raw.size) return null
        val len = raw[offset].toInt() and 0xFF
        if (len < 34 || offset + len > raw.size) return null
        val extentLba = le32(raw, offset + 2)
        val dataLen = le32(raw, offset + 10)
        val flags = raw[offset + 25].toInt() and 0xFF
        val idLen = raw[offset + 32].toInt() and 0xFF
        if (offset + 33 + idLen > offset + len || idLen == 0) return null
        if (idLen == 1 && (raw[offset + 33] == 0.toByte() || raw[offset + 33] == 1.toByte())) {
            return RawDirRecord("", extentLba, dataLen, flags)
        }
        val rawName = if (joliet) {
            decodeUtf16Be(raw, offset + 33, idLen)
        } else {
            String(raw, offset + 33, idLen, Charsets.ISO_8859_1)
        }
        val stripped = rawName.substringBefore(';')
        return RawDirRecord(stripped, extentLba, dataLen, flags)
    }

    internal fun sanitizeIsoName(name: String): String? {
        if (name.isEmpty() || name == "." || name == "..") return null
        val clean = name.replace('\\', '/').trim('/')
        if (clean.isEmpty() || '\u0000' in clean || '/' in clean || clean == "." || clean == "..") {
            throw SecurityException("Caminho inválido na tabela da imagem ISO: $name")
        }
        return clean
    }

    private fun matchesCd001(sec: ByteArray): Boolean =
        sec.size >= 7 && (0 until 5).all { sec[1 + it] == ISO_VOL_STD_ID[it] } && sec[6] == 1.toByte()

    private fun isJolietEscape(sec: ByteArray): Boolean {
        if (sec.size < 91) return false
        return sec[88] == 0x25.toByte() && sec[89] == 0x2F.toByte() &&
            (sec[90] == 0x45.toByte() || sec[90] == 0x43.toByte() || sec[90] == 0x40.toByte())
    }

    private fun decodeUtf16Be(bytes: ByteArray, offset: Int, len: Int): String {
        val evenLen = len and 1.inv()
        return if (evenLen <= 0) "" else String(bytes, offset, evenLen, Charsets.UTF_16BE)
    }

    private fun le32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    private data class RawDirRecord(
        val name: String,
        val extentLba: Long,
        val dataLen: Long,
        val flags: Int,
    ) {
        val isDirectory: Boolean get() = (flags and 0x02) != 0
        val hasMoreExtents: Boolean get() = (flags and 0x80) != 0
    }

    companion object {
        const val MAX_SFO_BYTES = 1 * 1024 * 1024
        const val MAX_MEDIA_BYTES = 16 * 1024 * 1024
    }
}
