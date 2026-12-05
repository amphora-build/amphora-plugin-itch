package build.amphora.plugin.itch

import build.amphora.plugin.CatalogPage
import build.amphora.plugin.GameVariant
import build.amphora.plugin.LaunchTargetSpec
import build.amphora.plugin.PluginContract
import build.amphora.plugin.SourceGame
import java.util.Locale

internal data class ItchUser(val id: Long, val username: String, val displayName: String) {
    val label: String get() = displayName.ifBlank { username }
}

internal data class ItchGame(
    val id: Long,
    val title: String,
    val developer: String?,
    val coverUrl: String?,
    val stillCoverUrl: String?,
    val pWindows: Boolean,
    val downloadKeyId: Long?,
    val summary: String? = null,
    val storeUrl: String? = null,
    val minPriceCents: Int = 0,
    val classification: String = "game",
) {
    val sourceGameId: String get() = id.toString()
    val preferredCoverUrl: String? get() = stillCoverUrl?.ifBlank { null } ?: coverUrl?.ifBlank { null }
    val requiresPurchase: Boolean get() = minPriceCents > 0 && downloadKeyId == null

    fun formatPrice(): String = String.format(Locale.US, "$%.2f", minPriceCents / 100.0)

    fun toSummary(unsupportedNoWindows: String, unsupportedPaid: (String) -> String = { "Paid ($it)" }): SourceGame =
        SourceGame().apply {
            sourceGameId = this@ItchGame.sourceGameId
            title = this@ItchGame.title.ifBlank { "Game #$id" }
            developer = this@ItchGame.developer
            steamAppId = 0L
            sizeBytes = 0L
            version = null
            unsupportedReason = when {
                !pWindows -> unsupportedNoWindows
                requiresPurchase -> unsupportedPaid(formatPrice())
                else -> null
            }
            variants = emptyList()
            summary = this@ItchGame.summary?.take(MAX_SUMMARY_CHARS)
            storeUrl = this@ItchGame.storeUrl
        }

    fun toDetail(
        uploads: List<ItchUpload>,
        unsupportedNoWindows: String,
        unsupportedPaid: (String) -> String = { "Paid ($it)" },
    ): SourceGame = toSummary(unsupportedNoWindows, unsupportedPaid).apply {
        if (requiresPurchase) {
            unsupportedReason = unsupportedPaid(formatPrice())
            variants = emptyList()
            return@apply
        }
        val winUploads = uploads.filter { it.isWindowsRunnable }
        if (winUploads.isEmpty()) {
            unsupportedReason = unsupportedNoWindows
            variants = emptyList()
        } else {
            unsupportedReason = null
            val defaultId = ItchUpload.pickDefaultId(winUploads)
            variants = winUploads.map { it.toVariant(isDefault = it.id == defaultId) }
            sizeBytes = winUploads.firstOrNull { it.id == defaultId }?.sizeBytes ?: 0L
        }
    }

    companion object {
        private const val MAX_SUMMARY_CHARS = 240
    }
}

internal data class ItchUpload(
    val id: Long,
    val filename: String,
    val displayName: String,
    val sizeBytes: Long,
    val md5Hash: String,
    val updatedAt: String,
    val channelName: String,
    val buildId: Long,
    val pWindows: Boolean,
) {
    val isArchive: Boolean
        get() = filename.endsWith(".zip", ignoreCase = true)

    val isExecutable: Boolean
        get() = filename.endsWith(".exe", ignoreCase = true)

    val isWindowsRunnable: Boolean
        get() {
            if (!pWindows) return false
            val lower = filename.lowercase(Locale.ROOT)
            if (NON_WINDOWS_EXTENSIONS.any { lower.endsWith(it) }) return false
            return true
        }

    val buildToken: String
        get() {
            val rev = when {
                buildId > 0L -> "b$buildId"
                md5Hash.isNotBlank() -> md5Hash
                updatedAt.isNotBlank() -> updatedAt
                else -> sizeBytes.toString()
            }
            return "$id:$rev"
        }

    fun toVariant(isDefault: Boolean): GameVariant = GameVariant().apply {
        id = this@ItchUpload.id.toString()
        label = displayName.ifBlank { channelName.ifBlank { filename.ifBlank { "Upload #$id" } } }
        sizeBytes = this@ItchUpload.sizeBytes.coerceAtLeast(0L)
        buildToken = this@ItchUpload.buildToken
        this.isDefault = isDefault
    }

    companion object {
        private val NON_WINDOWS_EXTENSIONS = listOf(
            ".dmg",
            ".pkg",
            ".appimage",
            ".deb",
            ".rpm",
            ".apk",
            ".aab",
            ".ipa",
            ".sh",
            ".tar.gz",
            ".tar.xz",
        )

        fun pickDefaultId(uploads: List<ItchUpload>): Long? = uploads
            .sortedWith(
                compareByDescending<ItchUpload> { it.isArchive || it.isExecutable }
                    .thenByDescending { it.isArchive }
                    .thenByDescending { it.sizeBytes }
                    .thenBy { it.id },
            )
            .firstOrNull()
            ?.id
    }
}

internal data class ExeCandidate(val relPath: String, val sizeBytes: Long)

/**
 * Picks primary + secondary Windows launch targets from installed `.exe` files, filtering out
 * crash handlers, redistributables and uninstallers common in itch.io archives.
 */
internal object ExePicker {
    private val IGNORED_PATTERNS = listOf(
        "unitycrashhandler",
        "crashreportclient",
        "crashpad_handler",
        "unins",
        "uninstall",
        "vcredist",
        "dxsetup",
        "ue4prereq",
        "ueprereq",
        "unrealcefsubprocess",
        "notification_helper",
        "redist",
        "dotnetfx",
    )

    fun pick(gameTitle: String, candidates: List<ExeCandidate>): List<LaunchTargetSpec> {
        val valid = candidates.filter { it.relPath.endsWith(".exe", ignoreCase = true) }
        if (valid.isEmpty()) return emptyList()

        val filtered = valid.filterNot { isHelper(fileNameOf(it.relPath)) }.ifEmpty { valid }
        val normalizedTitle = normalize(gameTitle)
        val ranked = filtered.sortedWith(
            compareBy<ExeCandidate> { depthOf(it.relPath) }
                .thenByDescending { titleScore(normalizedTitle, normalize(baseNameOf(it.relPath))) }
                .thenByDescending { it.sizeBytes }
                .thenBy { it.relPath.lowercase(Locale.ROOT) },
        )

        return ranked.mapIndexed { index, exe ->
            val dir = exe.relPath.substringBeforeLast('/', "").ifEmpty { null }
            LaunchTargetSpec().apply {
                exeRelPath = exe.relPath
                workingDirRel = dir
                args = emptyArray()
                label = if (index == 0 && gameTitle.isNotBlank()) gameTitle else baseNameOf(exe.relPath)
                primary = index == 0
            }
        }
    }

    private fun isHelper(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        return IGNORED_PATTERNS.any { lower.contains(it) }
    }

    private fun depthOf(relPath: String): Int = relPath.count { it == '/' }

    private fun fileNameOf(relPath: String): String = relPath.substringAfterLast('/')

    private fun baseNameOf(relPath: String): String = fileNameOf(relPath).removeSuffix(".exe").removeSuffix(".EXE")

    private fun normalize(text: String): String = text.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun titleScore(normalizedTitle: String, normalizedBase: String): Int {
        if (normalizedTitle.isEmpty() || normalizedBase.isEmpty()) return 0
        return when {
            normalizedBase == normalizedTitle -> 3
            normalizedTitle.contains(normalizedBase) || normalizedBase.contains(normalizedTitle) -> 2
            else -> 0
        }
    }
}

/** Deterministic offset pager obeying both `pageSize` and the 64 KB Binder parcel budget (17 §3.3). */
internal object CatalogSlicer {
    // Conservative headroom below 64 KB (PluginContract.MAX_PAGE_BYTES) for Parcelable headers + UTF-16 strings.
    private const val SAFE_PAGE_BYTES = 56 * 1024

    fun slice(games: List<SourceGame>, pageToken: String?, pageSize: Int): CatalogPage {
        val limit = pageSize.coerceIn(1, PluginContract.MAX_PAGE_SIZE)
        val start = pageToken?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (start >= games.size) {
            return CatalogPage().apply {
                this.games = emptyList()
                nextPageToken = null
            }
        }
        val out = ArrayList<SourceGame>(minOf(limit, games.size - start))
        var bytes = 128
        var cursor = start
        while (cursor < games.size && out.size < limit) {
            val g = games[cursor]
            val est = estimateBytes(g)
            if (out.isNotEmpty() && bytes + est > SAFE_PAGE_BYTES) break
            out += g
            bytes += est
            cursor++
        }
        return CatalogPage().apply {
            this.games = out
            nextPageToken = if (cursor < games.size) cursor.toString() else null
        }
    }

    private fun estimateBytes(g: SourceGame): Int {
        fun str(s: String?): Int = 16 + (s?.length ?: 0) * 2
        return 112 + str(g.sourceGameId) + str(g.title) + str(g.developer) +
            str(g.version) + str(g.unsupportedReason) + str(g.summary) + str(g.storeUrl)
    }
}
