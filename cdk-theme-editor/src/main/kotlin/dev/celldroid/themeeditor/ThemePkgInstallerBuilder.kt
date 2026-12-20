package dev.celldroid.themeeditor

import dev.celldroid.api.ThemePackageService
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

class ReadyP3tNotStructuredException(message: String) : IllegalArgumentException(message)

/** Validates theme inputs, then hands package generation to PKG Studio. */
object ThemePkgInstallerBuilder {
    const val CONTENT_ID_LENGTH: Int = 36
    private const val DEFAULT_SERVICE_PREFIX = "UP0001"
    private const val DEFAULT_THEME_TITLE_ID = "THEM00001"

    fun isValidContentId(raw: String): Boolean {
        if (raw.length != CONTENT_ID_LENGTH) return false
        // Formato: XX0000-XXXXXXXXX_00-XXXXXXXXXXXXXXXX (36 caracteres ASCII)
        if (raw[6] != '-' || raw[16] != '_' || raw[19] != '-') return false
        for (i in 0..1) if (!isUpperAlnum(raw[i])) return false
        for (i in 2..5) if (!isAsciiDigit(raw[i])) return false
        for (i in 7..15) if (!isUpperAlnum(raw[i])) return false
        for (i in 17..18) if (!isAsciiDigit(raw[i])) return false
        for (i in 20..35) if (!isUpperAlnum(raw[i]) && raw[i] != '_') return false
        return true
    }

    fun resolveOrGenerateContentId(customContentId: String?, labelHint: String): String {
        val trimmed = customContentId?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            val normalized = trimmed.uppercase()
            require(isValidContentId(normalized)) {
                "Content ID inválido (esperado XX0000-XXXXXXXXX_00-XXXXXXXXXXXXXXXX): $trimmed"
            }
            return normalized
        }
        val tail = buildString(16) {
            for (ch in labelHint.uppercase()) {
                if (length >= 16) break
                when {
                    isUpperAlnum(ch) -> append(ch)
                    ch == ' ' || ch == '-' || ch == '_' -> append('_')
                }
            }
            while (length < 16) append('0')
        }
        return "$DEFAULT_SERVICE_PREFIX-${DEFAULT_THEME_TITLE_ID}_00-$tail"
    }

    /**
     * Fluxo 1: Reconstrói o tema P3T a partir da árvore CXML editada do projeto,
     * reabre e verifica o P3T resultante e empacota o instalador PKG.
     */
    fun buildFromRebuiltProject(
        project: ThemeProjectState,
        blobResolver: (ThemeAssetSlot) -> ByteArray,
        outputP3tFile: File,
        outputPkgFile: File,
        customContentId: String? = null,
        finalized: Boolean = false,
        packager: ThemePackageService,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): ThemePkgBuildResult {
        requireDistinctPaths(outputP3tFile, outputPkgFile)
        onProgress?.invoke(0.10f, outputP3tFile.name)
        val p3tBytes = P3tCxmlEngine.compileProject(project, blobResolver) { frac, detail ->
            if (frac != null) onProgress?.invoke(0.10f + frac * 0.40f, detail)
        }
        onProgress?.invoke(0.55f, outputP3tFile.name)
        val verification = P3tCxmlEngine.verifyRebuiltP3t(
            rebuiltBytes = p3tBytes,
            fileName = outputP3tFile.name,
            project = project,
            blobResolver = blobResolver,
        )
        require(verification.passed) {
            "Falha na verificação pós-reconstrução do P3T: ${verification.details.joinToString("; ")}"
        }
        writeFileAtomically(outputP3tFile, p3tBytes)

        val stem = P3tCxmlEngine.sanitizeFileStem(outputP3tFile.nameWithoutExtension)
        val contentId = resolveOrGenerateContentId(customContentId, stem)
        onProgress?.invoke(0.70f, outputPkgFile.name)
        packager.packTheme(outputP3tFile, outputPkgFile, contentId, finalized)
        onProgress?.invoke(1.0f, outputPkgFile.name)

        return ThemePkgBuildResult(
            outputPkgPath = outputPkgFile.canonicalPath,
            sourceP3tPath = outputP3tFile.canonicalPath,
            contentId = contentId,
            finalized = finalized,
            totalPkgBytes = outputPkgFile.length(),
            p3tBytes = p3tBytes.size,
            rebuiltFromProject = true,
            verification = verification,
        )
    }

    /**
     * Fluxo 2: Empacota um arquivo `.p3t` já compilado diretamente em `dev_hdd0/theme/<nome>.p3t`
     * sem reconstruir nem alterar nenhum byte do arquivo P3T original.
     */
    fun buildFromReadyP3t(
        readyP3tFile: File,
        outputPkgFile: File,
        customContentId: String? = null,
        finalized: Boolean = false,
        packager: ThemePackageService,
        onProgress: ((Float?, String) -> Unit)? = null,
    ): ThemePkgBuildResult {
        require(readyP3tFile.extension.equals("p3t", ignoreCase = true) && readyP3tFile.nameWithoutExtension.isNotBlank()) {
            "Informe um arquivo com extensão .p3t válido"
        }
        requireDistinctPaths(readyP3tFile, outputPkgFile)

        onProgress?.invoke(0.15f, readyP3tFile.name)
        val rawP3t = P3tCxmlEngine.readP3tFile(readyP3tFile)
        val inspection = P3tCxmlEngine.inspectBytes(rawP3t, readyP3tFile.name)
        if (!inspection.structured) {
            throw ReadyP3tNotStructuredException("val.readyNotStructured")
        }

        val stem = readyP3tFile.nameWithoutExtension.trim().also {
            require(it.isNotEmpty() && it.none { ch -> ch.isISOControl() || ch == '/' || ch == '\\' || ch == ':' }) {
                "Nome do arquivo P3T contém caracteres inválidos"
            }
        }
        val contentId = resolveOrGenerateContentId(customContentId, stem)
        onProgress?.invoke(0.55f, outputPkgFile.name)
        packager.packTheme(readyP3tFile, outputPkgFile, contentId, finalized)
        onProgress?.invoke(1.0f, outputPkgFile.name)

        return ThemePkgBuildResult(
            outputPkgPath = outputPkgFile.canonicalPath,
            sourceP3tPath = readyP3tFile.canonicalPath,
            contentId = contentId,
            finalized = finalized,
            totalPkgBytes = outputPkgFile.length(),
            p3tBytes = rawP3t.size,
            rebuiltFromProject = false,
            verification = null,
        )
    }

    internal fun writeFileAtomically(targetFile: File, bytes: ByteArray) {
        val parent = targetFile.canonicalFile.parentFile
            ?: throw IllegalArgumentException("Diretório de saída inválido: ${targetFile.path}")
        Files.createDirectories(parent.toPath())
        require(!Files.isSymbolicLink(targetFile.toPath())) { "Não é permitido sobrescrever link simbólico" }
        val tmp = File(parent, ".${targetFile.name}.${System.nanoTime()}.tmp")
        try {
            Files.write(
                tmp.toPath(),
                bytes,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            )
            try {
                Files.move(tmp.toPath(), targetFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    private fun requireDistinctPaths(a: File, b: File) {
        require(a.canonicalFile != b.canonicalFile) {
            "Os arquivos de entrada e saída devem ser distintos (${a.name})"
        }
    }

    private fun isUpperAlnum(ch: Char): Boolean = ch in 'A'..'Z' || ch in '0'..'9'
    private fun isAsciiDigit(ch: Char): Boolean = ch in '0'..'9'
}
