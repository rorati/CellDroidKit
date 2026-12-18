package dev.celldroid.plugins

import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.io.ChunkedOutputSink
import dev.celldroid.core.service.MergeOptions
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PackResult
import dev.celldroid.core.service.PkgDiffReport
import dev.celldroid.core.service.PkgInspection
import dev.celldroid.core.service.PkgMergePlan
import dev.celldroid.core.service.PkgMergeResult
import dev.celldroid.core.service.PkgVerificationReport
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.ResignResult
import dev.celldroid.core.service.UnpackResult
import dev.celldroid.isokit.BinCueConvertResult
import dev.celldroid.isokit.CueSheet
import dev.celldroid.isokit.FAT32_ISO_SPLIT_SIZE
import dev.celldroid.isokit.IrdDescriptor
import dev.celldroid.isokit.IrdVerificationReport
import dev.celldroid.isokit.IsoBuildResult
import dev.celldroid.isokit.IsoCryptoResult
import dev.celldroid.isokit.IsoExtractResult
import dev.celldroid.isokit.IsoInspection
import dev.celldroid.isokit.IsoKit
import dev.celldroid.isokit.IsoPatchResult
import dev.celldroid.isokit.IsoTreeInput
import dev.celldroid.pkgkit.PkgKit
import dev.celldroid.pkgkit.PkgKitMode
import dev.celldroid.pkgkit.PkgKitPreset
import kotlinx.coroutines.flow.Flow
import java.io.File

class PkgSuitePlugin(
    val kit: PkgKit,
) : ConsolePlugin {
    override val descriptor = ConsolePluginDescriptor(
        id = ConsolePluginId.PKG_SUITE,
        subtitle = "Empacotamento, inspeção, verificação, mesclagem em streaming e reassinatura de pacotes",
        supportedExtensions = setOf("pkg", "66600"),
        capabilities = setOf("pkg.inspect", "pkg.verify", "pkg.pack", "pkg.unpack", "pkg.merge", "pkg.resign", "pkg.diff"),
    )

    suspend fun inspect(file: File): PkgInspection = kit.inspect(file)

    suspend fun verify(file: File, verifyHanSignature: Boolean = true): PkgVerificationReport =
        kit.verify(file, verifyHanSignature)

    suspend fun packFolder(sourceDir: File, outputFile: File, options: PackOptions = PackOptions()): PackResult =
        kit.packFolder(sourceDir, outputFile, options)

    suspend fun packPreset(preset: PkgKitPreset, outputFile: File): PackResult =
        kit.packPreset(preset, outputFile)

    suspend fun unpack(file: File, outDir: File, selectedPaths: Set<String>? = null): UnpackResult =
        kit.unpack(file, outDir, selectedPaths)

    suspend fun resign(sourceFile: File, outputFile: File, mode: PkgKitMode, splitFat32: Boolean = false): ResignResult =
        kit.resign(sourceFile, outputFile, mode, splitFat32)

    suspend fun patchPackage(
        sourceFile: File,
        outputFile: File,
        replacements: List<PkgVirtualEntry> = emptyList(),
        removals: Set<String> = emptySet(),
        mode: PkgKitMode? = null,
        splitFat32: Boolean = false,
    ): PackResult = kit.patchPackage(sourceFile, outputFile, replacements, removals, mode, splitFat32)

    suspend fun diff(pkgA: File, pkgB: File): PkgDiffReport = kit.diff(pkgA, pkgB)

    suspend fun planMerge(sourcePackages: List<File>, options: MergeOptions = MergeOptions()): PkgMergePlan =
        kit.planMerge(sourcePackages, options)

    suspend fun mergePackages(
        sourcePackages: List<File>,
        outputFile: File,
        options: MergeOptions = MergeOptions(),
    ): PkgMergeResult = kit.mergePackages(sourcePackages, outputFile, options)

    fun mergePackagesFlow(
        sourcePackages: List<File>,
        outputFile: File,
        options: MergeOptions = MergeOptions(),
    ): Flow<PluginExecutionEvent<PkgMergeResult>> =
        kit.mergePackagesFlow(sourcePackages, outputFile, options).toPluginEvents()

    suspend fun splitFat32(
        source: File,
        outputBase: File = source,
        maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    ): List<File> = kit.splitFat32(source, outputBase, maxPartBytes)

    suspend fun joinFat32(parts: List<File>, destination: File): File = kit.joinFat32(parts, destination)
}

class IsoSuitePlugin(
    val kit: IsoKit,
) : ConsolePlugin {
    override val descriptor = ConsolePluginDescriptor(
        id = ConsolePluginId.ISO_SUITE,
        subtitle = "Construção seletiva por árvore, verificação por manifesto .ird, conversão .bin/.cue e divisão",
        supportedExtensions = setOf("iso", "ird", "cue", "bin"),
        capabilities = setOf("iso.inspect", "iso.buildFolder", "iso.buildTree", "iso.extract", "iso.verifyIrd", "iso.convertCue", "iso.crypto"),
    )

    suspend fun inspect(isoFile: File, key16: ByteArray? = null): IsoInspection = kit.inspect(isoFile, key16)

    suspend fun buildFromFolder(
        sourceDir: File,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        volumeId: String? = null,
    ): IsoBuildResult = kit.buildFromFolder(sourceDir, outputFile, splitFat32, maxPartBytes, volumeId)

    suspend fun buildFileTree(
        inputs: List<IsoTreeInput>,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        volumeId: String? = null,
    ): IsoBuildResult = kit.buildFileTree(inputs, outputFile, splitFat32, maxPartBytes, volumeId)

    fun buildFileTreeFlow(
        inputs: List<IsoTreeInput>,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
        volumeId: String? = null,
    ): Flow<PluginExecutionEvent<IsoBuildResult>> =
        kit.buildFileTreeFlow(inputs, outputFile, splitFat32, maxPartBytes, volumeId).isoToPluginEvents()

    suspend fun extract(
        isoFile: File,
        outDir: File,
        key16: ByteArray? = null,
        selectedPaths: Set<String>? = null,
    ): IsoExtractResult = kit.extract(isoFile, outDir, key16, selectedPaths)

    suspend fun parseIrd(irdFile: File): IrdDescriptor = kit.parseIrd(irdFile)

    suspend fun verifyWithIrd(isoFile: File, irdFile: File, key16: ByteArray? = null): IrdVerificationReport =
        kit.verifyWithIrd(isoFile, irdFile, key16)

    fun verifyWithIrdFlow(isoFile: File, irdFile: File, key16: ByteArray? = null): Flow<PluginExecutionEvent<IrdVerificationReport>> =
        kit.verifyWithIrdFlow(isoFile, irdFile, key16).isoToPluginEvents()

    suspend fun parseCue(cueFile: File): CueSheet = kit.parseCue(cueFile)

    suspend fun convertBinCueToIso(
        cueFile: File,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ): BinCueConvertResult = kit.convertBinCueToIso(cueFile, outputFile, splitFat32, maxPartBytes)

    fun convertBinCueToIsoFlow(
        cueFile: File,
        outputFile: File,
        splitFat32: Boolean = false,
        maxPartBytes: Long = FAT32_ISO_SPLIT_SIZE,
    ): Flow<PluginExecutionEvent<BinCueConvertResult>> =
        kit.convertBinCueToIsoFlow(cueFile, outputFile, splitFat32, maxPartBytes).isoToPluginEvents()

    suspend fun patchMinVersion(isoFile: File, targetVersion: String): IsoPatchResult =
        kit.patchMinVersion(isoFile, targetVersion)

    suspend fun encrypt(source: dev.celldroid.core.io.SeekableByteSource, outputSink: ChunkedOutputSink, key16: ByteArray): IsoCryptoResult =
        kit.encrypt(source, outputSink, key16)

    suspend fun decrypt(source: dev.celldroid.core.io.SeekableByteSource, outputSink: ChunkedOutputSink, key16: ByteArray): IsoCryptoResult =
        kit.decrypt(source, outputSink, key16)
}
