package dev.celldroid.core.catalog

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream

enum class CatalogTabTarget(
    val configKey: String,
    val jsonFileName: String,
    val label: String,
) {
    HOMEBREW("homebrew", "HOMEBREW.json", "Homebrews"),
    APPS("apps", "APPS.json", "Aplicativos"),
    GAMES("games", "GAMES.json", "Jogos"),
    UPDATES("updates", "UPDATES.json", "Atualizações"),
    DLC("DLC", "DLC.json", "Extras (DLC)"),
    DEMOS("demos", "DEMOS.json", "Demos"),
    EMULATORS("emulators", "EMULATORS.json", "Emuladores"),
    THEMES("themes", "THEMES.json", "Temas"),
    AVATARS("avatars", "AVATARS.json", "Avatares"),
}

enum class HomebrewCategory(
    val wireValue: String,
    val label: String,
) {
    UTILITIES("Utilities", "Utilitários"),
    MEDIA("Media", "Mídia"),
    EMULATORS("Emulators", "Emuladores"),
    GAMES("Games", "Jogos"),
    OTHER("Other", "Outros"),
}

data class CatalogPackageEntry(
    val id: String,
    val fileName: String,
    val title: String,
    val titleId: String,
    val contentId: String,
    val sizeBytes: Long,
    val region: String,
    val appVer: String?,
    val homebrewCategory: HomebrewCategory,
    val sha256: String?,
    val hasCover: Boolean,
    val releaseDate: String? = null,
)

/**
 * Gerador de listas `DATA` JSON e `pkg-manager-sources.json` compatíveis com
 * o ecossistema PKG Manager (`HunterBowTen/ps3-pkg-manager`).
 */
object PkgCatalogExporter {
    private val prettyJson = Json { prettyPrint = true }

    fun buildDataJson(
        entries: List<CatalogPackageEntry>,
        baseUrl: String,
    ): String {
        val cleanBase = baseUrl.trimEnd('/')
        val root = buildJsonObject {
            put("DATA", buildJsonObject {
                for (entry in entries) {
                    val encodedName = urlEncodePathSegment(entry.fileName)
                    val pkgUrl = "$cleanBase/files/${urlEncodePathSegment(entry.id)}/$encodedName"
                    put(pkgUrl, buildJsonObject {
                        put("title_id", entry.titleId.ifBlank { entry.id.take(9) })
                        if (entry.contentId.isNotBlank()) {
                            put("content_id", entry.contentId)
                        }
                        put("name", entry.title.ifBlank { entry.fileName })
                        put("size", entry.sizeBytes)
                        put("region", entry.region.ifBlank { "ALL" })
                        entry.appVer?.trim()?.takeIf { it.isNotEmpty() }?.let { put("app_ver", it) }
                        put("homebrew_category", entry.homebrewCategory.wireValue)
                        entry.sha256?.trim()?.takeIf { it.isNotEmpty() }?.let { put("sha256", it.lowercase()) }
                        if (entry.hasCover) {
                            put("cover_url", "$cleanBase/covers/${urlEncodePathSegment(entry.id)}.png")
                        }
                        entry.releaseDate?.trim()?.takeIf { it.isNotEmpty() }?.let { put("release_date", it) }
                    })
                }
            })
        }
        return prettyJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), root) + "\n"
    }

    fun buildSourcesJson(
        tab: CatalogTabTarget,
        catalogUrl: String,
    ): String {
        val root = buildJsonObject {
            put(tab.configKey, catalogUrl)
        }
        return prettyJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), root) + "\n"
    }

    fun inferRegion(contentId: String): String {
        val upper = contentId.trim().uppercase()
        return when {
            upper.startsWith("UP") || upper.startsWith("UT") -> "USA"
            upper.startsWith("EP") || upper.startsWith("ET") -> "EUR"
            upper.startsWith("JP") || upper.startsWith("JT") -> "JPN"
            upper.startsWith("HP") || upper.startsWith("KP") -> "ASIA"
            else -> "ALL"
        }
    }

    fun inferHomebrewCategory(title: String, categoryCode: String?): HomebrewCategory {
        val lower = title.lowercase()
        return when {
            listOf(
                "snes", "nes", "n64", "salsa", "retro", "emu", "amiga", "uae4all",
                "scumm", "notdc", "fbneo", "pgen", "ppsspp",
            ).any { it in lower } -> HomebrewCategory.EMULATORS
            listOf(
                "media", "player", "youtube", "vanced", "jelly", "movian", "video",
            ).any { it in lower } -> HomebrewCategory.MEDIA
            listOf(
                "manager", "man", "health", "tool", "prep", "ftp", "pkg", "iris",
                "artemis", "studio", "remote", "multiman",
            ).any { it in lower } -> HomebrewCategory.UTILITIES
            categoryCode.equals("DG", ignoreCase = true) ||
                categoryCode.equals("GD", ignoreCase = true) -> HomebrewCategory.GAMES
            else -> HomebrewCategory.OTHER
        }
    }

    fun urlEncodePathSegment(segment: String): String {
        val bytes = segment.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(bytes.size)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val isUnreserved = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            if (isUnreserved) {
                out.write(c)
            } else {
                out.write('%'.code)
                out.write(HEX_UPPER[c ushr 4].code)
                out.write(HEX_UPPER[c and 0x0F].code)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private const val HEX_UPPER = "0123456789ABCDEF"
}
