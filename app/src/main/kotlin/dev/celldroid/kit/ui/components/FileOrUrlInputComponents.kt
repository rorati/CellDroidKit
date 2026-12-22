package dev.celldroid.kit.ui.components

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioShapes
import dev.celldroid.kit.ui.theme.expressiveContentSize
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class ActiveInputSource {
    NONE,
    FILE,
    URL,
}

fun resolveActiveInputSource(
    urlText: String,
    selectedFileRef: String?,
    preferFileWhenBothPresent: Boolean = true,
): ActiveInputSource {
    val hasFile = !selectedFileRef.isNullOrBlank()
    val hasUrl = urlText.isNotBlank()
    return when {
        hasFile && hasUrl -> if (preferFileWhenBothPresent) ActiveInputSource.FILE else ActiveInputSource.URL
        hasFile -> ActiveInputSource.FILE
        hasUrl -> ActiveInputSource.URL
        else -> ActiveInputSource.NONE
    }
}

@Immutable
data class FileOrUrlInput(
    val url: String = "",
    val localRef: String? = null,
    val localDisplayName: String? = null,
    val activeSource: ActiveInputSource = resolveActiveInputSource(url, localRef),
) {
    val effectiveValue: String
        get() = when (activeSource) {
            ActiveInputSource.FILE -> localRef?.takeIf { it.isNotBlank() } ?: url
            ActiveInputSource.URL -> url.takeIf { it.isNotBlank() } ?: localRef.orEmpty()
            ActiveInputSource.NONE -> ""
        }

    fun withExternalValue(rawValue: String, resolvedDisplayName: String? = null): FileOrUrlInput {
        val trimmed = rawValue.trim()
        return when {
            trimmed.isEmpty() -> copy(
                url = "",
                localRef = null,
                localDisplayName = null,
                activeSource = ActiveInputSource.NONE,
            )
            isLocalFileReference(trimmed) -> copy(
                localRef = trimmed,
                localDisplayName = resolvedDisplayName ?: if (trimmed == localRef) localDisplayName else null,
                activeSource = ActiveInputSource.FILE,
            )
            else -> copy(
                url = rawValue,
                activeSource = ActiveInputSource.URL,
            )
        }
    }

    fun onUrlEdited(nextUrl: String): FileOrUrlInput {
        val nextActive = when {
            nextUrl.isNotBlank() -> ActiveInputSource.URL
            !localRef.isNullOrBlank() -> ActiveInputSource.FILE
            else -> ActiveInputSource.NONE
        }
        return copy(url = nextUrl, activeSource = nextActive)
    }

    fun onLocalFileRemoved(): FileOrUrlInput {
        val nextActive = if (url.isNotBlank()) ActiveInputSource.URL else ActiveInputSource.NONE
        return copy(localRef = null, localDisplayName = null, activeSource = nextActive)
    }

    fun onActiveSourceSelected(source: ActiveInputSource): FileOrUrlInput {
        val validSource = when (source) {
            ActiveInputSource.FILE -> if (!localRef.isNullOrBlank()) ActiveInputSource.FILE else resolveActiveInputSource(url, localRef)
            ActiveInputSource.URL -> if (url.isNotBlank()) ActiveInputSource.URL else resolveActiveInputSource(url, localRef)
            ActiveInputSource.NONE -> ActiveInputSource.NONE
        }
        return copy(activeSource = validSource)
    }
}

fun isLocalFileReference(raw: String?): Boolean {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return false
    return startsWithLocalSchemeOrAndroidPath(trimmed)
}

fun resolveLocalFileDisplayName(
    contentResolver: ContentResolver?,
    raw: String?,
    fallback: String,
): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return fallback
    if (trimmed.startsWith("content://", ignoreCase = true) && contentResolver != null) {
        val queried = queryContentDisplayName(contentResolver, trimmed)
        if (!queried.isNullOrBlank()) {
            return sanitizeSelectedFileLabel(queried, fallback)
        }
    }
    return sanitizeSelectedFileLabel(trimmed, fallback)
}

@Composable
fun rememberResolvedLocalFileDisplayName(
    raw: String?,
    explicitDisplayName: String? = null,
    fallback: String,
): String {
    val context = LocalContext.current
    val trimmed = raw?.trim().orEmpty()
    val explicitClean = explicitDisplayName?.trim()?.takeIf { it.isNotEmpty() }
    var resolved by remember(trimmed, explicitClean, fallback) {
        mutableStateOf(
            when {
                explicitClean != null -> sanitizeSelectedFileLabel(explicitClean, fallback)
                trimmed.isEmpty() -> fallback
                else -> sanitizeSelectedFileLabel(trimmed, fallback)
            },
        )
    }
    LaunchedEffect(trimmed, explicitClean, fallback) {
        if (explicitClean == null && trimmed.startsWith("content://", ignoreCase = true)) {
            val queried = withContext(Dispatchers.IO) {
                queryContentDisplayName(context.contentResolver, trimmed)
            }
            if (!queried.isNullOrBlank()) {
                resolved = sanitizeSelectedFileLabel(queried, fallback)
            }
        }
    }
    return resolved
}

private fun queryContentDisplayName(resolver: ContentResolver, uriString: String): String? = runCatching {
    resolver.query(Uri.parse(uriString), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) cursor.getString(idx)?.trim()?.takeIf { it.isNotEmpty() } else null
        } else {
            null
        }
    }
}.getOrNull()

/**
 * Extrai apenas o nome final de exibição de um caminho ou URI local (`content://`, `file://` ou
 * caminho absoluto Android), sem expor prefixos técnicos, diretórios ou identificadores opacos.
 */
fun sanitizeSelectedFileLabel(raw: String?, fallback: String): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return fallback

    val lower = trimmed.lowercase(Locale.ROOT)
    val isContentUri = lower.startsWith("content://")
    val isFileUri = lower.startsWith("file://")
    val isAndroidAbsPath = startsWithAndroidAbsolutePath(trimmed)

    val pathCandidate = when {
        isContentUri -> trimmed
            .substring("content://".length)
            .substringBefore('?')
            .substringBefore('#')
            .substringAfter('/', missingDelimiterValue = "")
        isFileUri -> trimmed
            .substring("file://".length)
            .substringBefore('?')
            .substringBefore('#')
            .substringAfter('/', missingDelimiterValue = "")
        else -> trimmed
    }

    if (pathCandidate.isBlank()) return fallback

    val decoded = decodePercentUtf8(pathCandidate).trimEnd('/', '\\')
    if (decoded.isBlank()) return fallback

    var leaf = decoded
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .trim()

    if (':' in leaf) {
        leaf = leaf.substringAfterLast(':').trim()
    }

    if (leaf.isEmpty() || leaf == "." || leaf == "..") return fallback
    if ('/' in leaf || '\\' in leaf || containsLocalReferenceCandidate(leaf)) return fallback
    if (isContentUri && isOpaqueContentProviderSegment(leaf)) return fallback
    if ((isFileUri || isAndroidAbsPath) && isOpaqueAndroidStorageSegment(leaf)) return fallback

    return leaf
}

/**
 * Substitui URIs locais (`content://...`, `file://...`), caminhos locais absolutos do Android
 * (`/storage/...`, `/data/...`, `/sdcard/...`, `/mnt/...`) e caminhos relativos locais de arquivo
 * presentes em textos de exibição pelo nome limpo ou rótulo seguro, preservando links HTTP/HTTPS,
 * caminhos remotos de console e textos benignos de interface intactos.
 */
fun sanitizeInlineLocalUris(text: String, fallback: String): String {
    if (!containsLocalReferenceCandidate(text)) {
        if ('/' !in text && '\\' !in text) return text
        return enforceFailClosedLocalUriSanitization(
            text = text,
            fallback = fallback,
            requireStandaloneRelativeFilePath = true,
        )
    }

    val firstPass = sanitizeInlineLocalUrisSinglePass(text, fallback)
    return enforceFailClosedLocalUriSanitization(
        text = firstPass,
        fallback = fallback,
        requireStandaloneRelativeFilePath = false,
    )
}

private fun sanitizeInlineLocalUrisSinglePass(text: String, fallback: String): String {
    val out = StringBuilder(text.length)
    var index = 0
    while (index < text.length) {
        if (isRemoteUrlBoundary(text, index) && matchesRemoteUrlSchemeAt(text, index)) {
            val urlEnd = scanRemoteUrlEnd(text, index)
            out.append(text, index, urlEnd)
            index = urlEnd
            continue
        }
        if (matchesRemoteConsolePathAt(text, index)) {
            val remoteEnd = scanRemoteConsolePathEnd(text, index)
            out.append(text, index, remoteEnd)
            index = remoteEnd
            continue
        }
        if (matchesLocalReferenceAt(text, index)) {
            if (index > 0 && text[index - 1] == ':' && (index < 2 || !text[index - 2].isWhitespace())) {
                out.append(' ')
            }
            val openQuote = if (index > 0 && (text[index - 1] == '"' || text[index - 1] == '\'' || text[index - 1] == '’')) {
                text[index - 1]
            } else {
                null
            }
            var end = if (openQuote != null) {
                var qEnd = index
                while (qEnd < text.length && text[qEnd] != '\n' && text[qEnd] != '\r') {
                    val qc = text[qEnd]
                    val matchesCloseQuote = qc == openQuote ||
                        ((openQuote == '\'' || openQuote == '’') && (qc == '\'' || qc == '’'))
                    if (matchesCloseQuote) {
                        val isInternalApostrophe = (openQuote == '\'' || openQuote == '’') &&
                            qEnd > index &&
                            (isPathWordChar(text[qEnd - 1]) || text[qEnd - 1] in ",/:%") &&
                            qEnd + 1 < text.length &&
                            (isPathWordChar(text[qEnd + 1]) || text[qEnd + 1] == '/' || text[qEnd + 1] == '%')
                        if (!isInternalApostrophe) break
                    }
                    qEnd++
                }
                qEnd
            } else {
                scanUnquotedLocalReferenceEnd(text, index)
            }
            var forceAmbiguousFallback = false
            if (openQuote == null) {
                val ambiguousEnd = detectAmbiguousUnstrippedSubpathEnd(text, index, end)
                if (ambiguousEnd > end) {
                    end = ambiguousEnd
                    forceAmbiguousFallback = true
                }
            }
            var token = text.substring(index, end)
            var trailingPunct = ""
            while (token.isNotEmpty() && token.last() in ".,;:!?)]\"'’") {
                if (token.last() == ')' && hasUnmatchedOpenParen(token.dropLast(1))) {
                    break
                }
                if (token.last() == ']' && hasUnmatchedOpenBracket(token.dropLast(1))) {
                    break
                }
                trailingPunct = token.last() + trailingPunct
                token = token.dropLast(1)
            }
            val safeLabel = if (forceAmbiguousFallback) {
                val cleanTailLeaf = token.substringAfterLast('/').trim()
                if (cleanTailLeaf.isNotEmpty() &&
                    cleanTailLeaf.none { it in ";|<>" } &&
                    hasAlphaFileExtension(cleanTailLeaf)
                ) {
                    sanitizeSelectedFileLabel(cleanTailLeaf, fallback)
                } else {
                    fallback
                }
            } else {
                sanitizeSelectedFileLabel(token, fallback)
            }
            out.append(if (containsLocalReferenceCandidate(safeLabel) || '/' in safeLabel || '\\' in safeLabel) fallback else safeLabel)
            out.append(trailingPunct)
            index = end
        } else {
            out.append(text[index])
            index++
        }
    }
    return out.toString()
}

internal fun enforceFailClosedLocalUriSanitization(
    text: String,
    fallback: String,
    requireStandaloneRelativeFilePath: Boolean = false,
): String {
    if (!containsLocalReferenceCandidate(text) && '/' !in text && '\\' !in text) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        if (isRemoteUrlBoundary(text, i) && matchesRemoteUrlSchemeAt(text, i)) {
            val urlEnd = scanRemoteUrlEnd(text, i)
            out.append(text, i, urlEnd)
            i = urlEnd
            continue
        }
        if (matchesRemoteConsolePathAt(text, i)) {
            val remoteEnd = scanRemoteConsolePathEnd(text, i)
            out.append(text, i, remoteEnd)
            i = remoteEnd
            continue
        }
        if (matchesLocalReferenceAt(text, i)) {
            var end = i
            while (end < text.length &&
                text[end] != '\n' &&
                text[end] != '\r' &&
                !text[end].isWhitespace() &&
                text[end] !in ",;|>\"')"
            ) {
                end++
            }
            out.append(fallback)
            i = if (end > i) end else i + 1
            continue
        }
        if (text[i] !in "([{\"'’" && !text[i].isWhitespace() && isTokenCheckBoundary(text, i)) {
            val singleTokEnd = scanCandidateTokenEnd(text, i)
            val singleToken = if (singleTokEnd > i) text.substring(i, singleTokEnd) else ""
            val singleHasSlash = singleToken.isNotEmpty() && if (requireStandaloneRelativeFilePath) {
                isStandaloneRelativeFilePathToken(singleToken)
            } else {
                hasUnstrippedLocalPathFragment(singleToken)
            }
            val multiTokEnd = scanMultiWordRelativeLocalPathEnd(
                text = text,
                startIndex = i,
                requireStandaloneRelativeFilePath = requireStandaloneRelativeFilePath,
            )
            val replaceEnd = when {
                singleHasSlash && multiTokEnd > singleTokEnd -> multiTokEnd
                singleHasSlash -> singleTokEnd
                multiTokEnd > i -> multiTokEnd
                else -> -1
            }
            if (replaceEnd > i) {
                var core = text.substring(i, replaceEnd)
                var trailing = ""
                while (core.isNotEmpty() && core.last() in ".,;:!?)]\"'’") {
                    if (core.last() == ')' && hasUnmatchedOpenParen(core.dropLast(1))) break
                    if (core.last() == ']' && hasUnmatchedOpenBracket(core.dropLast(1))) break
                    trailing = core.last() + trailing
                    core = core.dropLast(1)
                }
                out.append(fallback)
                out.append(trailing)
                i = replaceEnd
                continue
            }
        }
        out.append(text[i])
        i++
    }
    return out.toString()
}

private fun hasUnmatchedOpenParen(s: String): Boolean {
    var depth = 0
    for (c in s) {
        if (c == '(') depth++
        else if (c == ')' && depth > 0) depth--
    }
    return depth > 0
}

private fun hasUnmatchedOpenBracket(s: String): Boolean {
    var depth = 0
    for (c in s) {
        if (c == '[') depth++
        else if (c == ']' && depth > 0) depth--
    }
    return depth > 0
}

private fun isRemoteUrlBoundary(text: String, index: Int): Boolean =
    index == 0 || text[index - 1].isWhitespace() || text[index - 1] in "([{\"'’=,;|<>:"

private fun matchesRemoteUrlSchemeAt(text: String, index: Int): Boolean =
    REMOTE_URL_SCHEMES.any { matchesSchemeAt(text, index, it) }

private fun scanRemoteUrlEnd(text: String, startIndex: Int): Int {
    val hasLeadingSingleQuote = startIndex > 0 && (text[startIndex - 1] == '\'' || text[startIndex - 1] == '’')
    var end = startIndex
    while (end < text.length && !text[end].isWhitespace() && text[end] !in "\"<>|") {
        val c = text[end]
        if (c == '\'' || c == '’') {
            val isInternalApostrophe = end > startIndex &&
                !text[end - 1].isWhitespace() &&
                end + 1 < text.length &&
                (isPathWordChar(text[end + 1]) || text[end + 1] in "%/-_~")
            val beforeDelimiterOrEnd = end + 1 >= text.length ||
                text[end + 1].isWhitespace() ||
                text[end + 1] in "],;|>)<>\""
            if ((hasLeadingSingleQuote && !isInternalApostrophe) || beforeDelimiterOrEnd) {
                break
            }
        }
        if ((c == ')' && !hasUnmatchedOpenParen(text.substring(startIndex, end))) ||
            (c == ']' && !hasUnmatchedOpenBracket(text.substring(startIndex, end)))
        ) {
            break
        }
        if (c == ',' || c == ';') {
            var peek = end + 1
            while (peek < text.length && (text[peek] == ' ' || text[peek] == '\t' || text[peek] in "([{\"'’")) {
                peek++
            }
            if (peek < text.length && (
                    matchesLocalReferenceAt(text, peek) ||
                        matchesRemoteUrlSchemeAt(text, peek) ||
                        matchesRemoteConsolePathAt(text, peek)
                    )
            ) {
                break
            }
        }
        end++
    }
    return end
}

private fun scanRemoteConsolePathEnd(text: String, startIndex: Int): Int {
    val lineEnd = run {
        var i = startIndex
        while (i < text.length && text[i] != '\n' && text[i] != '\r') i++
        i
    }
    var cursor = startIndex
    while (cursor < lineEnd && text[cursor] == '/') {
        val segStart = cursor + 1
        if (segStart >= lineEnd || text[segStart].isWhitespace() || text[segStart] in ")]\"'’,;|<>") {
            return segStart
        }
        val nextSlash = findNextPathSlashInSegment(text, segStart, lineEnd, allowInternalComma = true)
        if (nextSlash > segStart) {
            cursor = nextSlash
        } else {
            var leafEnd = scanLeafFileNameEnd(text, segStart, lineEnd)
            while (leafEnd > segStart && text[leafEnd - 1] in ".,;:!?") {
                leafEnd--
            }
            return leafEnd
        }
    }
    var end = cursor
    while (end < lineEnd && !text[end].isWhitespace() && text[end] !in "\"'’<>|,;") {
        if ((text[end] == ')' && !hasUnmatchedOpenParen(text.substring(startIndex, end))) ||
            (text[end] == ']' && !hasUnmatchedOpenBracket(text.substring(startIndex, end)))
        ) {
            break
        }
        end++
    }
    return end
}

private fun scanUnquotedLocalReferenceEnd(text: String, startIndex: Int): Int {
    val lineEnd = run {
        var i = startIndex
        while (i < text.length && text[i] != '\n' && text[i] != '\r') i++
        i
    }
    if (matchesSchemeAt(text, startIndex, "content://")) {
        val hasLeadingSingleQuote = startIndex > 0 && (text[startIndex - 1] == '\'' || text[startIndex - 1] == '’')
        var end = startIndex
        var parenDepth = 0
        while (end < lineEnd && !text[end].isWhitespace()) {
            val c = text[end]
            if (c == '(') {
                parenDepth++
            } else if (c == ')') {
                if (parenDepth == 0) break
                parenDepth--
            } else if (parenDepth == 0 && (c == '\'' || c == '’')) {
                val isInternalApostrophe = end > startIndex &&
                    !text[end - 1].isWhitespace() &&
                    end + 1 < lineEnd &&
                    (isPathWordChar(text[end + 1]) || text[end + 1] in "%/-_~")
                val beforeDelimiterOrEnd = end + 1 >= lineEnd ||
                    text[end + 1].isWhitespace() ||
                    text[end + 1] in "];|>)\"" ||
                    (text[end + 1] == ',' && shouldBreakContentUriAtComma(text, startIndex, end + 1, lineEnd))
                if ((hasLeadingSingleQuote && !isInternalApostrophe) || beforeDelimiterOrEnd) {
                    break
                }
            } else if (parenDepth == 0 && c == ',') {
                if (shouldBreakContentUriAtComma(text, startIndex, end, lineEnd)) {
                    break
                }
            } else if (parenDepth == 0 && c in "]\";|>") {
                break
            }
            end++
        }
        return end
    }

    var cursor = if (matchesSchemeAt(text, startIndex, "file://")) {
        val afterScheme = startIndex + "file://".length
        val firstSlash = text.indexOf('/', afterScheme)
        if (firstSlash in afterScheme until lineEnd) firstSlash else afterScheme
    } else {
        startIndex
    }

    while (cursor < lineEnd && text[cursor] == '/') {
        val segStart = cursor + 1
        if (segStart >= lineEnd || text[segStart].isWhitespace() || text[segStart] in ")]\"'’,;|>") {
            return segStart
        }
        val nextSlash = findNextPathSlashInSegment(text, segStart, lineEnd)
        if (nextSlash > segStart) {
            cursor = nextSlash
        } else {
            return scanLeafFileNameEnd(text, segStart, lineEnd)
        }
    }

    var fallbackEnd = cursor
    while (fallbackEnd < lineEnd && !text[fallbackEnd].isWhitespace() && text[fallbackEnd] !in ")]\"'’,;|>") {
        fallbackEnd++
    }
    return fallbackEnd
}

private fun isClosingSingleQuoteAtTokenEnd(text: String, quoteIndex: Int, lineEnd: Int): Boolean {
    val afterQuote = quoteIndex + 1
    return afterQuote >= lineEnd ||
        text[afterQuote].isWhitespace() ||
        text[afterQuote] in "],;|>)\""
}

private fun containsPercentEncodedPathSeparator(text: String, startIndex: Int, endIndex: Int): Boolean {
    var i = startIndex
    while (i + 2 < endIndex) {
        if (text[i] == '%') {
            val h1 = text[i + 1]
            val h2 = text[i + 2]
            if ((h1 == '2' && (h2 == 'F' || h2 == 'f')) ||
                (h1 == '5' && (h2 == 'C' || h2 == 'c')) ||
                (h1 == '3' && (h2 == 'A' || h2 == 'a'))
            ) {
                return true
            }
        }
        i++
    }
    return false
}

private fun shouldBreakContentUriAtComma(
    text: String,
    startIndex: Int,
    commaIndex: Int,
    lineEnd: Int,
): Boolean {
    if (commaIndex + 1 >= lineEnd) return true
    val next = text[commaIndex + 1]
    if (next.isWhitespace() || next in "])}\"") return true
    if ((next == '\'' || next == '’') && isClosingSingleQuoteAtTokenEnd(text, commaIndex + 1, lineEnd)) {
        return true
    }
    if (matchesLocalReferenceAt(text, commaIndex + 1) ||
        matchesRemoteUrlSchemeAt(text, commaIndex + 1) ||
        matchesRemoteConsolePathAt(text, commaIndex + 1)
    ) {
        return true
    }
    var peek = commaIndex + 1
    while (peek < lineEnd && text[peek] in "([{\"'’") {
        peek++
    }
    if (peek > commaIndex + 1 && peek < lineEnd && (
            matchesLocalReferenceAt(text, peek) ||
                matchesRemoteUrlSchemeAt(text, peek) ||
                matchesRemoteConsolePathAt(text, peek)
            )
    ) {
        return true
    }
    val beforeCommaDecoded = decodePercentUtf8(text.substring(startIndex, commaIndex))
    val leafBeforeComma = beforeCommaDecoded
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .substringAfterLast(':')
    if (!isKnownSafeSplitFileExtension(leafBeforeComma)) return false

    var sawEncodedSlash = false
    var sawRawSlash = false
    var lookahead = commaIndex + 1
    while (lookahead < lineEnd &&
        !text[lookahead].isWhitespace() &&
        text[lookahead] !in "];|>)\""
    ) {
        val lc = text[lookahead]
        if ((lc == '\'' || lc == '’') && isClosingSingleQuoteAtTokenEnd(text, lookahead, lineEnd)) {
            break
        }
        if (lc == ',') {
            val nextAfterComma = lookahead + 1
            if (nextAfterComma >= lineEnd ||
                text[nextAfterComma].isWhitespace() ||
                text[nextAfterComma] in "])}\"" ||
                ((text[nextAfterComma] == '\'' || text[nextAfterComma] == '’') &&
                    isClosingSingleQuoteAtTokenEnd(text, nextAfterComma, lineEnd)) ||
                matchesLocalReferenceAt(text, nextAfterComma) ||
                matchesRemoteUrlSchemeAt(text, nextAfterComma) ||
                matchesRemoteConsolePathAt(text, nextAfterComma)
            ) {
                break
            }
        }
        if (lc == '/' || lc == '\\') {
            sawRawSlash = true
        } else if (lc == '%' && lookahead + 2 < lineEnd) {
            val h1 = text[lookahead + 1]
            val h2 = text[lookahead + 2]
            if ((h1 == '2' && (h2 == 'F' || h2 == 'f')) ||
                (h1 == '5' && (h2 == 'C' || h2 == 'c'))
            ) {
                sawEncodedSlash = true
                break
            }
        }
        lookahead++
    }
    if (sawEncodedSlash) return false
    if (sawRawSlash) {
        return containsPercentEncodedPathSeparator(text, startIndex, commaIndex)
    }
    return true
}

private fun findNextPathSlashInSegment(
    text: String,
    segStart: Int,
    lineEnd: Int,
    allowInternalComma: Boolean = true,
): Int {
    val maxDirLen = minOf(lineEnd, segStart + 160)
    var slashPos = -1
    var parenDepth = 0
    var bracketDepth = 0
    var lastWordStart = segStart
    var i = segStart
    while (i < maxDirLen) {
        if (i > segStart && (matchesEmbeddedLocalReferenceAt(text, i) || matchesRemoteUrlSchemeAt(text, i) || matchesRemoteConsolePathAt(text, i))) {
            return -1
        }
        val c = text[i]
        when {
            c == '/' -> {
                slashPos = i
                break
            }
            c == ' ' -> {
                lastWordStart = i + 1
            }
            c == '(' -> parenDepth++
            c == ')' -> {
                if (parenDepth == 0) return -1
                parenDepth--
            }
            c == '[' -> bracketDepth++
            c == ']' -> {
                if (bracketDepth == 0) return -1
                bracketDepth--
            }
            c == '\'' || c == '’' -> {
                if (parenDepth == 0 && bracketDepth == 0) {
                    val validApostrophe = i > segStart &&
                        !text[i - 1].isWhitespace() &&
                        i + 1 < lineEnd &&
                        (isPathWordChar(text[i + 1]) || text[i + 1] == '/')
                    if (!validApostrophe) return -1
                }
            }
            c in "\"<>|;" -> return -1
            c == ',' && parenDepth == 0 && bracketDepth == 0 -> {
                if (!allowInternalComma || !isDirectoryInternalComma(text, segStart, lastWordStart, i, lineEnd)) {
                    return -1
                }
                if (i + 1 < lineEnd && text[i + 1] != ' ') {
                    lastWordStart = i + 1
                }
            }
            c == ':' && parenDepth == 0 && bracketDepth == 0 -> return -1
        }
        i++
    }
    if (slashPos <= segStart) return -1
    if (text[slashPos - 1].isWhitespace() || text[slashPos - 1] == ',') return -1
    if (slashPos + 1 < lineEnd && text[slashPos + 1].isWhitespace()) return -1

    val candidate = text.substring(segStart, slashPos)
    if (candidate.none { it.isWhitespace() }) {
        return slashPos
    }

    val words = candidate.split(' ').filter { it.isNotEmpty() }
    if (words.size > 10) return -1
    val firstWord = words.first()
    if (firstWord.last() in ";:!?" ||
        (firstWord.last() == '.' && !isLikelyAbbreviationToken(firstWord)) ||
        hasLikelyFileExtension(firstWord.trimEnd(','))
    ) {
        return -1
    }
    for (wIdx in 1 until words.lastIndex) {
        val w = words[wIdx]
        if (w.last() in ";:!?") return -1
    }
    return slashPos
}

private fun isLikelyAbbreviationToken(word: String): Boolean {
    val trimmed = word.trimEnd(',')
    if (!trimmed.endsWith('.') || trimmed.length !in 2..5) return false
    val stem = trimmed.dropLast(1)
    return stem.all { it.isLetter() } && stem.first().isUpperCase()
}

private fun hasMixedCaseLetters(s: String): Boolean {
    var hasUpper = false
    var hasLower = false
    for (ch in s) {
        if (ch.isUpperCase()) hasUpper = true
        else if (ch.isLowerCase()) hasLower = true
        if (hasUpper && hasLower) return true
    }
    return false
}

private fun isDirectoryInternalComma(
    text: String,
    segStart: Int,
    lastWordStart: Int,
    commaIndex: Int,
    lineEnd: Int,
): Boolean {
    if (commaIndex <= segStart) return false
    val prev = text[commaIndex - 1]
    if (prev.isWhitespace() || prev in ",;:!?\"'<>|") return false
    val wordBefore = stripOuterLeafPunctuation(text.substring(lastWordStart.coerceAtMost(commaIndex), commaIndex))
    if (wordBefore.isEmpty() || hasLikelyFileExtension(wordBefore)) return false
    var afterComma = commaIndex + 1
    while (afterComma < lineEnd && text[afterComma] == ' ') {
        afterComma++
    }
    if (afterComma >= lineEnd) return false
    val next = text[afterComma]
    if (next.isWhitespace() || next in "/\\,;:!?)]\"'<>|") return false
    if (matchesEmbeddedLocalReferenceAt(text, afterComma) ||
        matchesRemoteUrlSchemeAt(text, afterComma) ||
        matchesRemoteConsolePathAt(text, afterComma)
    ) {
        return false
    }
    return true
}

private fun isPathWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

private fun hasAlphaFileExtension(token: String): Boolean {
    val clean = stripOuterLeafPunctuation(token)
    val dot = clean.lastIndexOf('.')
    if (dot <= 0 || dot == clean.lastIndex) return false
    val ext = clean.substring(dot + 1)
    if (ext.length !in 1..10 || !ext.all { it.isLetterOrDigit() }) return false
    if (hasMixedCaseLetters(ext)) return false
    return ext.any { it.isLetter() }
}

private val KNOWN_SAFE_SPLIT_EXTENSIONS = setOf(
    "pkg", "iso", "bin", "json", "sfo", "cdk", "pkglist", "obb", "mp4", "mkv", "avi", "mp3", "wav", "ogg",
    "zip", "7z", "rar", "tar", "gz", "xz", "bz2", "zst",
    "txt", "log", "md", "csv", "tsv", "xml", "html", "htm", "ini", "cfg", "conf", "cnf", "yaml", "yml", "properties",
    "dat", "rap", "edat", "sdat", "rif", "act", "pfd", "trp", "vfs", "psv", "mcs", "mcr", "vmc", "vm1", "vm2",
    "png", "jpg", "jpeg", "webp", "gif", "bmp", "ico", "dds", "gim",
    "cue", "img", "mdf", "mds", "ccd", "chd", "cso", "zso", "pbp",
    "elf", "self", "fself", "sprx", "prx", "pup", "db", "sqlite", "sqlite3", "bak", "tmp", "part", "apk", "pdf",
)

private fun isKnownSafeSplitFileExtension(token: String): Boolean {
    val clean = stripOuterLeafPunctuation(token)
    val dot = clean.lastIndexOf('.')
    if (dot <= 0 || dot == clean.lastIndex) return false
    val ext = clean.substring(dot + 1)
    if (hasMixedCaseLetters(ext)) return false
    val lower = ext.lowercase(Locale.ROOT)
    if (lower in KNOWN_SAFE_SPLIT_EXTENSIONS) return true
    return isNumericSplitArchiveExtension(clean.substring(0, dot), ext)
}

private fun detectAmbiguousUnstrippedSubpathEnd(text: String, startIndex: Int, initialEnd: Int): Int {
    val lineEnd = run {
        var idx = initialEnd
        while (idx < text.length && text[idx] != '\n' && text[idx] != '\r') idx++
        idx
    }
    if (initialEnd >= lineEnd) return initialEnd
    val initialLeaf = decodePercentUtf8(text.substring(startIndex, initialEnd))
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .substringAfterLast(':')
    val isCommaSpaceContinuation = text[initialEnd] == ',' && initialEnd + 1 < lineEnd && text[initialEnd + 1] == ' '
    if (text[initialEnd] in ",;|" && isKnownSafeSplitFileExtension(initialLeaf)) {
        if (!isCommaSpaceContinuation) {
            return initialEnd
        }
        var prevNonWs = startIndex - 1
        while (prevNonWs >= 0 && (text[prevNonWs] == ' ' || text[prevNonWs] == '\t')) prevNonWs--
        if (prevNonWs >= 0 && text[prevNonWs] == ',') {
            return initialEnd
        }
        var afterCommaWs = initialEnd + 1
        while (afterCommaWs < lineEnd && text[afterCommaWs] == ' ') afterCommaWs++
        if (afterCommaWs >= lineEnd || findNextPathSlashInSegment(text, afterCommaWs, lineEnd) < 0) {
            return initialEnd
        }
    }
    var boundary = initialEnd
    while (boundary < lineEnd) {
        if (boundary > initialEnd && (
                matchesEmbeddedLocalReferenceAt(text, boundary) ||
                    matchesRemoteUrlSchemeAt(text, boundary) ||
                    matchesRemoteConsolePathAt(text, boundary)
                )
        ) {
            break
        }
        boundary++
    }
    if (boundary <= initialEnd) return initialEnd
    val tail = text.substring(initialEnd, boundary)
    if (!hasAnyUnstrippedLocalPathToken(tail)) return initialEnd
    val lastSlashOffset = maxOf(tail.lastIndexOf('/'), tail.lastIndexOf('\\'))
    if (lastSlashOffset < 0) return initialEnd
    val absLastSlash = initialEnd + lastSlashOffset
    return scanLeafFileNameEnd(text, absLastSlash + 1, boundary)
}

private fun hasAnyUnstrippedLocalPathToken(span: String): Boolean {
    if ('/' !in span && '\\' !in span) return false
    var idx = 0
    while (idx < span.length) {
        while (idx < span.length && (span[idx].isWhitespace() || span[idx] in "([{}]),;|<>\"'")) idx++
        if (idx >= span.length) break
        if ((isRemoteUrlBoundary(span, idx) && matchesRemoteUrlSchemeAt(span, idx)) ||
            matchesRemoteConsolePathAt(span, idx)
        ) {
            idx = if (matchesRemoteUrlSchemeAt(span, idx)) {
                scanRemoteUrlEnd(span, idx)
            } else {
                scanRemoteConsolePathEnd(span, idx)
            }
            continue
        }
        val tokEnd = scanCandidateTokenEnd(span, idx)
        if (tokEnd <= idx) {
            idx++
            continue
        }
        if (hasUnstrippedLocalPathFragment(span.substring(idx, tokEnd))) {
            return true
        }
        idx = tokEnd
    }
    return false
}

private fun isTokenCheckBoundary(text: String, index: Int): Boolean =
    index == 0 || text[index - 1].isWhitespace() || text[index - 1] in "([{}])\"'’=,;|<>:"

private fun scanMultiWordRelativeLocalPathEnd(
    text: String,
    startIndex: Int,
    requireStandaloneRelativeFilePath: Boolean = false,
): Int {
    val lineEnd = run {
        var idx = startIndex
        while (idx < text.length && text[idx] != '\n' && text[idx] != '\r') idx++
        idx
    }
    val hasLeadingSingleQuote = startIndex > 0 && (text[startIndex - 1] == '\'' || text[startIndex - 1] == '’')
    var parenDepth = 0
    var bracketDepth = 0
    var lastWordStart = startIndex
    var clauseEnd = startIndex
    while (clauseEnd < lineEnd) {
        val c = text[clauseEnd]
        if (c in ";|<>\":") break
        if (clauseEnd > startIndex && (
                (isRemoteUrlBoundary(text, clauseEnd) && matchesRemoteUrlSchemeAt(text, clauseEnd)) ||
                    matchesRemoteConsolePathAt(text, clauseEnd) ||
                    matchesEmbeddedLocalReferenceAt(text, clauseEnd)
                )
        ) {
            break
        }
        if (c == ' ' || c == '\t') {
            lastWordStart = clauseEnd + 1
            clauseEnd++
            continue
        }
        if (c == '(') {
            parenDepth++
            clauseEnd++
            continue
        }
        if (c == ')') {
            if (parenDepth > 0) {
                parenDepth--
            } else {
                val continuesPath = clauseEnd + 1 < lineEnd &&
                    (text[clauseEnd + 1] == '/' || text[clauseEnd + 1] == '\\' || isPathWordChar(text[clauseEnd + 1]))
                if (!continuesPath) break
            }
            clauseEnd++
            continue
        }
        if (c == '[') {
            bracketDepth++
            clauseEnd++
            continue
        }
        if (c == ']') {
            if (bracketDepth > 0) {
                bracketDepth--
            } else {
                val continuesPath = clauseEnd + 1 < lineEnd &&
                    (text[clauseEnd + 1] == '/' || text[clauseEnd + 1] == '\\' || isPathWordChar(text[clauseEnd + 1]))
                if (!continuesPath) break
            }
            clauseEnd++
            continue
        }
        if (c == ',' && parenDepth == 0 && bracketDepth == 0) {
            if (!isDirectoryInternalComma(text, startIndex, lastWordStart, clauseEnd, lineEnd)) {
                break
            }
            if (clauseEnd + 1 < lineEnd && text[clauseEnd + 1] != ' ' && text[clauseEnd + 1] != '\t') {
                lastWordStart = clauseEnd + 1
            }
            clauseEnd++
            continue
        }
        if (c == '\'' || c == '’') {
            if (clauseEnd == startIndex || text[clauseEnd - 1].isWhitespace()) break
            val isInternal = clauseEnd + 1 < lineEnd &&
                (isPathWordChar(text[clauseEnd + 1]) || text[clauseEnd + 1] == '/' || text[clauseEnd + 1] == '\\')
            val beforeDelimiterOrEnd = clauseEnd + 1 >= lineEnd ||
                text[clauseEnd + 1] in "],;|>)<>\""
            if ((hasLeadingSingleQuote && !isInternal) || beforeDelimiterOrEnd) {
                break
            }
        }
        clauseEnd++
    }
    if (clauseEnd <= startIndex) return -1
    val span = text.substring(startIndex, clauseEnd)
    if ('/' !in span && '\\' !in span) return -1

    var firstValidSlash = -1
    var pDepth = 0
    var bDepth = 0
    for (pos in span.indices) {
        when (span[pos]) {
            '(' -> pDepth++
            ')' -> if (pDepth > 0) pDepth--
            '[' -> bDepth++
            ']' -> if (bDepth > 0) bDepth--
            '/', '\\' -> if (pDepth == 0 && bDepth == 0) {
                val prevOk = pos > 0 && !span[pos - 1].isWhitespace()
                val nextOk = pos + 1 == span.length || !span[pos + 1].isWhitespace()
                if (prevOk && nextOk) {
                    var tokStart = pos
                    while (tokStart > 0 && !span[tokStart - 1].isWhitespace()) tokStart--
                    var tokEnd = pos + 1
                    while (tokEnd < span.length && !span[tokEnd].isWhitespace()) tokEnd++
                    val slashCandidate = span.substring(tokStart, tokEnd)
                    val isValidSlash = if (requireStandaloneRelativeFilePath) {
                        isStandaloneRelativeFilePathToken(slashCandidate)
                    } else {
                        hasUnstrippedLocalPathFragment(slashCandidate)
                    }
                    if (isValidSlash) {
                        firstValidSlash = pos
                        break
                    }
                }
            }
        }
    }
    if (firstValidSlash < 0) return -1

    val prefixBeforeFirstSlash = span.substring(0, firstValidSlash)
    if (prefixBeforeFirstSlash.isEmpty() ||
        prefixBeforeFirstSlash.first().isWhitespace() ||
        prefixBeforeFirstSlash.last().isWhitespace()
    ) {
        return -1
    }
    if (requireStandaloneRelativeFilePath && ('/' in prefixBeforeFirstSlash || '\\' in prefixBeforeFirstSlash)) {
        return -1
    }
    val wordsBeforeFirstSlash = prefixBeforeFirstSlash.split(' ', '\t').filter { it.isNotEmpty() }
    if (wordsBeforeFirstSlash.isEmpty() || wordsBeforeFirstSlash.size > 10) return -1

    var prevIdx = startIndex - 1
    while (prevIdx >= 0 && (
            text[prevIdx] == ' ' ||
                text[prevIdx] == '\t' ||
                (requireStandaloneRelativeFilePath && text[prevIdx] in "\"'’")
            )
    ) {
        prevIdx--
    }
    val isHardListItem = prevIdx >= 0 &&
        text[prevIdx] in if (requireStandaloneRelativeFilePath) ",;|=:" else ",;|="

    if (wordsBeforeFirstSlash.size > 1) {
        if (requireStandaloneRelativeFilePath && !isHardListItem) return -1
        for (wIdx in 0 until wordsBeforeFirstSlash.lastIndex) {
            val w = wordsBeforeFirstSlash[wIdx]
            if (w.last() in ";:!?") return -1
            val wNoTrailingComma = w.trimEnd(',')
            if (wNoTrailingComma.isEmpty()) return -1
            if (!isHardListItem) {
                if (wNoTrailingComma.last() == '.' && !isLikelyAbbreviationToken(wNoTrailingComma)) return -1
                val stripped = stripOuterLeafPunctuation(wNoTrailingComma).lowercase(Locale.ROOT)
                if (stripped in LEAF_PROSE_STOPWORDS) return -1
            }
        }
    }

    var cursor = startIndex + firstValidSlash
    while (cursor < clauseEnd && (text[cursor] == '/' || text[cursor] == '\\')) {
        val segStart = cursor + 1
        if (segStart >= clauseEnd || text[segStart].isWhitespace() || text[segStart] in ")]\"'’,;|<>") {
            return segStart
        }
        if (text[cursor] == '\\') {
            return scanCandidateTokenEnd(text, segStart).coerceAtMost(clauseEnd)
        }
        val nextSlash = findNextPathSlashInSegment(text, segStart, clauseEnd)
        if (nextSlash > segStart) {
            cursor = nextSlash
        } else {
            return scanLeafFileNameEnd(text, segStart, clauseEnd)
        }
    }
    return cursor
}

private fun scanCandidateTokenEnd(text: String, startIndex: Int): Int {
    var end = startIndex
    while (end < text.length &&
        text[end] != '\n' &&
        text[end] != '\r' &&
        !text[end].isWhitespace() &&
        text[end] !in ",;|<>\""
    ) {
        if (end > startIndex &&
            ((isRemoteUrlBoundary(text, end) && matchesRemoteUrlSchemeAt(text, end)) ||
                matchesRemoteConsolePathAt(text, end))
        ) {
            break
        }
        val c = text[end]
        if (c == '\'' || c == '’') {
            val isInternalApostrophe = end > startIndex &&
                end + 1 < text.length &&
                (isPathWordChar(text[end + 1]) || text[end + 1] == '/' || text[end + 1] == '\\')
            if (!isInternalApostrophe) break
            end++
            continue
        }
        if (c == ')' && !hasUnmatchedOpenParen(text.substring(startIndex, end))) {
            val continuesPath = end + 1 < text.length &&
                (text[end + 1] == '/' || text[end + 1] == '\\' || isPathWordChar(text[end + 1]))
            if (!continuesPath) break
        }
        if (c == ']' && !hasUnmatchedOpenBracket(text.substring(startIndex, end))) {
            val continuesPath = end + 1 < text.length &&
                (text[end + 1] == '/' || text[end + 1] == '\\' || isPathWordChar(text[end + 1]))
            if (!continuesPath) break
        }
        end++
    }
    return end
}

private fun isStandaloneRelativeFilePathToken(rawToken: String): Boolean {
    var core = rawToken
    while (core.isNotEmpty() && core.first() in "([{") core = core.drop(1)
    while (core.isNotEmpty() && core.last() in ".,;:!?)]\"'’") core = core.dropLast(1)
    if (core.isEmpty() || isBenignProseSlashToken(core)) return false
    if ('\\' in core) return true
    if ('/' !in core) return false
    val segments = core.trim('/').split('/')
    if (segments.all { seg -> seg.isEmpty() || seg.all { it.isDigit() } }) return false
    val leaf = core.substringAfterLast('/')
    if (hasLikelyFileExtension(leaf)) return true
    if (core.count { it == '/' } >= 2 && segments.count { it.isNotEmpty() } >= 2) return true
    return false
}

private fun hasUnstrippedLocalPathFragment(rawToken: String): Boolean {
    var core = rawToken
    while (core.isNotEmpty() && core.first() in "([{") core = core.drop(1)
    while (core.isNotEmpty() && core.last() in ".,;:!?)]\"'") core = core.dropLast(1)
    if (core.isEmpty()) return false
    if ('\\' in core) return true
    if ('/' !in core) return false
    if (isBenignProseSlashToken(core)) return false
    return true
}

private fun isBenignProseSlashToken(token: String): Boolean {
    val lower = token.lowercase(Locale.ROOT)
    if (lower in BENIGN_SLASH_TOKENS) return true
    val slash = lower.indexOf('/')
    if (slash <= 0 || slash != lower.lastIndexOf('/') || slash == lower.lastIndex) return false
    val left = lower.substring(0, slash)
    val right = lower.substring(slash + 1)
    if (left.all { it.isDigit() } && right.all { it.isDigit() }) return true
    return false
}

private val BENIGN_SLASH_TOKENS = setOf(
    "e/s", "i/o", "n/a", "s/n", "c/o",
    "b/s", "kb/s", "mb/s", "gb/s", "kib/s", "mib/s", "gib/s",
    "tcp/ip", "http/1.1", "http/2",
)

private fun scanLeafFileNameEnd(text: String, segStart: Int, lineEnd: Int): Int {
    var firstTokenEnd = segStart
    var parenDepth = 0
    var bracketDepth = 0
    while (firstTokenEnd < lineEnd && !text[firstTokenEnd].isWhitespace()) {
        if (firstTokenEnd > segStart && (
                matchesEmbeddedLocalReferenceAt(text, firstTokenEnd) ||
                    matchesRemoteUrlSchemeAt(text, firstTokenEnd) ||
                    matchesRemoteConsolePathAt(text, firstTokenEnd)
                )
        ) {
            break
        }
        val c = text[firstTokenEnd]
        when {
            c == '(' -> parenDepth++
            c == ')' -> {
                if (parenDepth == 0) break
                parenDepth--
            }
            c == '[' -> bracketDepth++
            c == ']' -> {
                if (bracketDepth == 0) break
                bracketDepth--
            }
            parenDepth == 0 && bracketDepth == 0 && (c == '\'' || c == '’') -> {
                val validLeafApostrophe = firstTokenEnd > segStart &&
                    !text[firstTokenEnd - 1].isWhitespace() &&
                    firstTokenEnd + 1 < lineEnd &&
                    isPathWordChar(text[firstTokenEnd + 1])
                if (!validLeafApostrophe) break
            }
            parenDepth == 0 && bracketDepth == 0 && c in "\",;|>" -> break
        }
        firstTokenEnd++
    }
    val rawFirst = stripOuterLeafPunctuation(text.substring(segStart, firstTokenEnd))
    if (rawFirst.isEmpty() ||
        hasLikelyFileExtension(rawFirst) ||
        (text.getOrNull(firstTokenEnd - 1)?.let { it in ",;:!?" } == true)
    ) {
        return firstTokenEnd
    }

    var probe = firstTokenEnd
    var wordCount = 1
    while (probe < lineEnd && wordCount < 7) {
        var wsEnd = probe
        while (wsEnd < lineEnd && text[wsEnd] == ' ') wsEnd++
        if (wsEnd == probe || wsEnd >= lineEnd || wsEnd - probe > 1) break
        if (matchesEmbeddedLocalReferenceAt(text, wsEnd) || matchesRemoteUrlSchemeAt(text, wsEnd) || matchesRemoteConsolePathAt(text, wsEnd)) {
            break
        }
        var nextWordEnd = wsEnd
        var wordParenDepth = parenDepth
        var wordBracketDepth = bracketDepth
        while (nextWordEnd < lineEnd && !text[nextWordEnd].isWhitespace()) {
            if (nextWordEnd > wsEnd && (
                    matchesEmbeddedLocalReferenceAt(text, nextWordEnd) ||
                        matchesRemoteUrlSchemeAt(text, nextWordEnd) ||
                        matchesRemoteConsolePathAt(text, nextWordEnd)
                    )
            ) {
                break
            }
            val c = text[nextWordEnd]
            when {
                c == '(' -> wordParenDepth++
                c == ')' -> {
                    if (wordParenDepth == 0) break
                    wordParenDepth--
                }
                c == '[' -> wordBracketDepth++
                c == ']' -> {
                    if (wordBracketDepth == 0) break
                    wordBracketDepth--
                }
                wordParenDepth == 0 && wordBracketDepth == 0 && (c == '\'' || c == '’') -> {
                    val validWordApostrophe = nextWordEnd > wsEnd &&
                        !text[nextWordEnd - 1].isWhitespace() &&
                        nextWordEnd + 1 < lineEnd &&
                        isPathWordChar(text[nextWordEnd + 1])
                    if (!validWordApostrophe) break
                }
                wordParenDepth == 0 && wordBracketDepth == 0 && c in "\",;|>" -> break
            }
            nextWordEnd++
        }
        if (nextWordEnd == wsEnd) break
        val rawWord = text.substring(wsEnd, nextWordEnd)
        if ("://" in rawWord || rawWord.startsWith('/')) break
        val strippedWord = stripOuterLeafPunctuation(rawWord)
        if (strippedWord.isEmpty() || strippedWord.lowercase(Locale.ROOT) in LEAF_PROSE_STOPWORDS) break
        wordCount++
        parenDepth = wordParenDepth
        bracketDepth = wordBracketDepth
        if (hasLikelyFileExtension(strippedWord)) {
            return nextWordEnd
        }
        if (rawWord.last() in ".,;:!?") break
        probe = nextWordEnd
    }
    return firstTokenEnd
}

private fun stripOuterLeafPunctuation(raw: String): String {
    var token = raw
    while (token.isNotEmpty() && token.last() in ".,;:!?\"'’") {
        token = token.dropLast(1)
    }
    while (token.isNotEmpty() && token.last() == ')' && !hasUnmatchedOpenParen(token.dropLast(1))) {
        token = token.dropLast(1)
    }
    while (token.isNotEmpty() && token.last() == ']' && !hasUnmatchedOpenBracket(token.dropLast(1))) {
        token = token.dropLast(1)
    }
    return token
}

private fun isNumericSplitArchiveExtension(stem: String, ext: String): Boolean {
    if (ext.length != 3 || !ext.all { it.isDigit() }) return false
    if (stem.none { it.isLetter() }) return false
    val isShortVersionStem = stem.length >= 2 &&
        (stem[0] == 'v' || stem[0] == 'V') &&
        stem.drop(1).all { it.isDigit() }
    return !isShortVersionStem
}

private fun hasLikelyFileExtension(token: String): Boolean {
    val dot = token.lastIndexOf('.')
    if (dot <= 0 || dot == token.lastIndex) return false
    val ext = token.substring(dot + 1)
    if (ext.length !in 1..10 || !ext.all { it.isLetterOrDigit() }) return false
    if (hasMixedCaseLetters(ext)) return false
    if (ext.any { it.isLetter() }) return true
    return isNumericSplitArchiveExtension(token.substring(0, dot), ext)
}

private val LEAF_PROSE_STOPWORDS = setOf(
    "e", "ou", "ao", "aos", "na", "no", "nas", "nos", "da", "do", "das", "dos", "de", "em",
    "para", "por", "com", "sem", "ate", "até", "foi", "não", "nao", "hoje",
    "to", "from", "in", "on", "at", "by", "for", "with", "and", "or", "into", "is", "was", "not",
    "en", "al", "del", "con", "sin", "y", "o", "es", "fue",
)

private val REMOTE_URL_SCHEMES = arrayOf(
    "https://",
    "http://",
    "ftps://",
    "ftp://",
)

private val REMOTE_CONSOLE_PATH_PREFIXES = arrayOf(
    "/dev_hdd",
    "/dev_usb",
    "/dev_bdvd",
    "/dev_flash",
    "/dev_ps2disc",
    "/dev_ps3disc",
    "/dev_blind",
    "/app_home",
    "/host_root",
)

private val ANDROID_LOCAL_PATH_PREFIXES = arrayOf(
    "/storage/",
    "/Android/data/",
    "/Android/obb/",
    "/Android/media/",
    "/data/",
    "/sdcard/",
    "/mnt/",
)

private fun matchesRemoteConsolePathAt(text: String, index: Int): Boolean =
    isRemoteUrlBoundary(text, index) &&
        REMOTE_CONSOLE_PATH_PREFIXES.any { matchesSchemeAt(text, index, it) }

private fun containsLocalReferenceCandidate(text: String): Boolean =
    text.contains("content://", ignoreCase = true) ||
        text.contains("file://", ignoreCase = true) ||
        ANDROID_LOCAL_PATH_PREFIXES.any { text.contains(it, ignoreCase = true) }

private fun startsWithLocalSchemeOrAndroidPath(text: String): Boolean =
    text.startsWith("content://", ignoreCase = true) ||
        text.startsWith("file://", ignoreCase = true) ||
        startsWithAndroidAbsolutePath(text)

private fun startsWithAndroidAbsolutePath(text: String): Boolean =
    ANDROID_LOCAL_PATH_PREFIXES.any { text.startsWith(it, ignoreCase = true) }

private fun matchesLocalReferenceAt(text: String, index: Int): Boolean =
    matchesSchemeAt(text, index, "content://") ||
        matchesSchemeAt(text, index, "file://") ||
        ANDROID_LOCAL_PATH_PREFIXES.any { matchesSchemeAt(text, index, it) }

private fun isEmbeddedLocalPathBoundary(text: String, index: Int): Boolean =
    index == 0 || text[index - 1].isWhitespace() || text[index - 1] in "([{\"'’=,;|<>:"

private fun matchesEmbeddedLocalReferenceAt(text: String, index: Int): Boolean =
    matchesSchemeAt(text, index, "content://") ||
        matchesSchemeAt(text, index, "file://") ||
        (isEmbeddedLocalPathBoundary(text, index) &&
            ANDROID_LOCAL_PATH_PREFIXES.any { matchesSchemeAt(text, index, it) })

private fun matchesSchemeAt(text: String, index: Int, scheme: String): Boolean =
    text.regionMatches(index, scheme, 0, scheme.length, ignoreCase = true)

private fun isOpaqueContentProviderSegment(segment: String): Boolean {
    val lower = segment.lowercase(Locale.ROOT)
    if (lower == "document" || lower == "tree" || lower == "root" || lower == "recent" || lower == "downloads") {
        return true
    }
    return '.' !in segment && segment.all { it.isDigit() }
}

private fun isOpaqueAndroidStorageSegment(segment: String): Boolean {
    val lower = segment.lowercase(Locale.ROOT)
    if (lower == "storage" || lower == "emulated" || lower == "sdcard" || lower == "self" || lower == "primary") {
        return true
    }
    return '.' !in segment && segment.all { it.isDigit() }
}

private fun decodePercentUtf8(input: String): String {
    if ('%' !in input) return input
    val bytes = ByteArrayOutputStream(input.length)
    var i = 0
    while (i < input.length) {
        val c = input[i]
        if (c == '%' && i + 2 < input.length) {
            val hi = Character.digit(input[i + 1], 16)
            val lo = Character.digit(input[i + 2], 16)
            if (hi >= 0 && lo >= 0) {
                bytes.write((hi shl 4) or lo)
                i += 3
                continue
            }
        }
        val charBytes = c.toString().toByteArray(StandardCharsets.UTF_8)
        bytes.write(charBytes, 0, charBytes.size)
        i++
    }
    return String(bytes.toByteArray(), StandardCharsets.UTF_8)
}

/**
 * Componente reutilizável para entrada combinada de link (URL) e arquivo local.
 * O campo de URL nunca é sobrescrito ou apagado pela seleção de arquivo, e o arquivo selecionado
 * aparece em linha dedicada apenas com o nome final limpo e ações de trocar/remover.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun FileOrUrlSourceInput(
    urlValue: String,
    onUrlValueChange: (String) -> Unit,
    urlLabel: String,
    selectedFileLabelOrUri: String?,
    onPickOrReplaceFile: () -> Unit,
    onRemoveFile: () -> Unit,
    modifier: Modifier = Modifier,
    urlPlaceholder: String? = null,
    pickFileButtonLabel: String? = null,
    selectedFileDisplayName: String? = null,
    showReplaceButton: Boolean = true,
    activeSource: ActiveInputSource = resolveActiveInputSource(urlValue, selectedFileLabelOrUri),
    onSelectActiveSource: ((ActiveInputSource) -> Unit)? = null,
    enabled: Boolean = true,
    urlErrorText: String? = null,
    pickFileEnabled: Boolean = enabled,
) {
    val scheme = MaterialTheme.colorScheme
    val hasSelectedFile = !selectedFileLabelOrUri.isNullOrBlank()
    val hasTypedUrl = urlValue.isNotBlank()
    val hasError = !urlErrorText.isNullOrBlank()
    val fallbackLabel = stringResource(R.string.file_source_selected_fallback)
    val cleanFileName = rememberResolvedLocalFileDisplayName(
        raw = selectedFileLabelOrUri,
        explicitDisplayName = selectedFileDisplayName,
        fallback = fallbackLabel,
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
    ) {
        OutlinedTextField(
            value = urlValue,
            onValueChange = onUrlValueChange,
            enabled = enabled,
            singleLine = true,
            isError = hasError,
            label = { Text(urlLabel) },
            placeholder = urlPlaceholder?.takeIf { it.isNotBlank() }?.let { ph -> { Text(ph) } },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Link,
                    contentDescription = null,
                )
            },
            trailingIcon = if (urlValue.isNotEmpty() && enabled) {
                {
                    IconButton(onClick = { onUrlValueChange("") }) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.action_clear),
                        )
                    }
                }
            } else {
                null
            },
            supportingText = if (hasError) {
                { Text(urlErrorText.orEmpty(), color = scheme.error) }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth(),
        )

        if (hasSelectedFile) {
            Surface(
                shape = PkgStudioShapes.medium,
                color = scheme.surfaceContainer,
                border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Description,
                            contentDescription = null,
                            tint = scheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = cleanFileName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        if (showReplaceButton) {
                            FilledTonalButton(
                                onClick = onPickOrReplaceFile,
                                enabled = enabled && pickFileEnabled,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(MdSpacing.xs))
                                Text(stringResource(R.string.file_source_replace))
                            }
                        }
                        OutlinedButton(
                            onClick = onRemoveFile,
                            enabled = enabled,
                            shapes = ButtonDefaults.shapes(),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.file_source_remove))
                        }
                    }
                }
            }
        } else if (!pickFileButtonLabel.isNullOrBlank()) {
            OutlinedButton(
                onClick = onPickOrReplaceFile,
                enabled = enabled && pickFileEnabled,
                shapes = ButtonDefaults.shapes(),
            ) {
                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(MdSpacing.xs))
                Text(pickFileButtonLabel)
            }
        }

        if (hasSelectedFile && hasTypedUrl && onSelectActiveSource != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                TonalToggleButton(
                    checked = activeSource == ActiveInputSource.FILE,
                    onCheckedChange = { if (it) onSelectActiveSource(ActiveInputSource.FILE) },
                    enabled = enabled,
                    shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = stringResource(R.string.file_source_active_file),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TonalToggleButton(
                    checked = activeSource == ActiveInputSource.URL,
                    onCheckedChange = { if (it) onSelectActiveSource(ActiveInputSource.URL) },
                    enabled = enabled,
                    shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = stringResource(R.string.file_source_active_url),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else if (activeSource == ActiveInputSource.FILE || activeSource == ActiveInputSource.URL) {
            val activeLabel = if (activeSource == ActiveInputSource.FILE) {
                stringResource(R.string.file_source_active_file)
            } else {
                stringResource(R.string.file_source_active_url)
            }
            Surface(
                shape = CircleShape,
                color = scheme.secondaryContainer,
                contentColor = scheme.onSecondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = activeLabel,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}
