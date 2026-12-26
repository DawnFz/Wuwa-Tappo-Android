package cn.ogay.wta.core.data

import cn.ogay.wta.core.network.ApiError
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

data class AppUpdateInfo(
    val version: String,
    val tag: String,
    val publishedAt: String,
    val url: String,
    val notes: String,
)

sealed interface UpdateCheckResult {
    data class Available(val info: AppUpdateInfo) : UpdateCheckResult
    data class UpToDate(val latestVersion: String) : UpdateCheckResult
    data class Failed(val error: ApiError) : UpdateCheckResult
}

/** Pure version comparison, response parsing, URL sanitization and changelog formatting rules. */
object AppUpdateRules {
    const val DEFAULT_UPDATE_URL = "https://wta.ogay.cn/update"
    const val FALLBACK_UPDATE_URL = "https://api.github.com/repos/DawnFz/Wuwa-Tappo-Android/releases/latest"
    const val DEFAULT_RELEASE_PAGE = "https://github.com/DawnFz/Wuwa-Tappo-Android/releases"

    private val SEMVER_REGEX = Regex("""^[vV]?(\d+)\.(\d+)\.(\d+)(-[0-9A-Za-z.-]+)?$""")
    private val DATE_PREFIX_REGEX = Regex("""^(\d{4}-\d{2}-\d{2})""")
    private val MD_LINK_REGEX = Regex("""\[([^\]]+)]\([^)]+\)""")
    private val INLINE_CODE_REGEX = Regex("""`([^`]+)`""")

    data class SemVer(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val prerelease: Boolean,
    )

    enum class NoteLineKind { HEADING, BULLET, PARAGRAPH }

    data class NoteLine(val kind: NoteLineKind, val text: String)

    fun parseVersion(raw: String?): SemVer? {
        val cleaned = raw?.trim().orEmpty()
        val match = SEMVER_REGEX.matchEntire(cleaned) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        val prerelease = match.groupValues[4].isNotEmpty()
        return SemVer(major, minor, patch, prerelease)
    }

    fun isNewer(remoteVersion: String?, currentVersion: String?): Boolean {
        val remote = parseVersion(remoteVersion) ?: return false
        val current = parseVersion(currentVersion) ?: return false
        return when {
            remote.major != current.major -> remote.major > current.major
            remote.minor != current.minor -> remote.minor > current.minor
            remote.patch != current.patch -> remote.patch > current.patch
            else -> current.prerelease && !remote.prerelease
        }
    }

    fun sanitizeReleaseUrl(raw: String?): String {
        val candidate = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return DEFAULT_RELEASE_PAGE
        val parsed = candidate.toHttpUrlOrNull() ?: return DEFAULT_RELEASE_PAGE
        if (parsed.scheme != "https") return DEFAULT_RELEASE_PAGE
        val host = parsed.host.lowercase(Locale.ROOT)
        val allowed = when {
            host == "ogay.cn" || host.endsWith(".ogay.cn") -> true
            host == "github.com" -> parsed.encodedPath.startsWith("/DawnFz/Wuwa-Tappo-Android")
            else -> false
        }
        return if (allowed) parsed.toString() else DEFAULT_RELEASE_PAGE
    }

    /** Parses either the Cloudflare Worker payload or the raw GitHub Releases API payload. */
    fun parseResponse(element: JsonElement): AppUpdateInfo? {
        val obj = element as? JsonObject ?: return null
        val tag = obj.stringField("tag")?.ifBlank { null }
            ?: obj.stringField("tag_name")?.ifBlank { null }
        val version = (obj.stringField("version")?.ifBlank { null } ?: tag)
            ?.removePrefix("v")?.removePrefix("V")?.trim()
            ?.takeIf { parseVersion(it) != null }
            ?: return null
        val publishedAt = obj.stringField("publishedAt")
            ?: obj.stringField("published_at")
            ?: ""
        val url = sanitizeReleaseUrl(obj.stringField("url") ?: obj.stringField("html_url"))
        val notes = (obj.stringField("notes") ?: obj.stringField("body") ?: "").trim()
        return AppUpdateInfo(
            version = version,
            tag = tag ?: "v$version",
            publishedAt = publishedAt,
            url = url,
            notes = notes,
        )
    }

    fun formatDateLabel(publishedAt: String): String =
        DATE_PREFIX_REGEX.find(publishedAt.trim())?.groupValues?.get(1).orEmpty()

    fun parseNotes(raw: String): List<NoteLine> {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return emptyList()
        val result = ArrayList<NoteLine>()
        for (line in normalized.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            when {
                trimmed.startsWith("### ") -> {
                    val heading = trimmed.removePrefix("### ").trim()
                    if (heading.isNotEmpty()) {
                        result += NoteLine(NoteLineKind.HEADING, mapHeading(heading))
                    }
                }
                trimmed.startsWith("## ") -> {
                    val heading = trimmed.removePrefix("## ").trim()
                    if (heading.isNotEmpty()) {
                        result += NoteLine(NoteLineKind.HEADING, mapHeading(heading))
                    }
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    val body = cleanInlineMarkdown(trimmed.drop(2).trim())
                    if (body.isNotEmpty()) {
                        result += NoteLine(NoteLineKind.BULLET, body)
                    }
                }
                else -> {
                    val body = cleanInlineMarkdown(trimmed)
                    if (body.isNotEmpty()) {
                        result += NoteLine(NoteLineKind.PARAGRAPH, body)
                    }
                }
            }
        }
        return result
    }

    private fun mapHeading(heading: String): String = when (heading.lowercase(Locale.ROOT)) {
        "added" -> "新增"
        "changed" -> "变更"
        "fixed" -> "修复"
        "removed" -> "移除"
        else -> heading
    }

    private fun cleanInlineMarkdown(text: String): String =
        text.replace(MD_LINK_REGEX, "$1").replace(INLINE_CODE_REGEX, "$1")

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()
}
