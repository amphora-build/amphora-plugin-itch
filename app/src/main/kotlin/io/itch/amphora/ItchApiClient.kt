package io.itch.amphora

import app.amphora.plugin.PluginError
import app.amphora.plugin.PluginException
import app.amphora.plugin.pluginError
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal data class DownloadStream(
    val input: InputStream,
    val totalBytes: Long,
    val resumed: Boolean,
    private val connection: HttpURLConnection,
) : AutoCloseable {
    override fun close() {
        try {
            input.close()
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * Official itch.io REST API client on Android's built-in `HttpURLConnection` (Conscrypt TLS 1.3).
 *
 * All synchronous metadata calls enforce strict `< 8 s` timeouts (17 §3.3). Auth failures (HTTP
 * 401/403 or itch.io `"invalid key"`) always map to `CODE_NEEDS_SETUP` (C3), never `CODE_NETWORK`.
 */
internal class ItchApiClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val authMessage: String = "Sign in to itch.io in plugin settings",
    private val networkMessage: String = "Could not reach itch.io",
) {
    private val normalizedBase = baseUrl.trimEnd('/')

    fun fetchProfile(): ItchUser {
        val json = try {
            getJson("/profile")
        } catch (e: PluginException) {
            if (e.error.code == PluginError.CODE_NOT_FOUND) getJson("/credentials/info") else throw e
        }
        val user = json.optJSONObject("user")
            ?: throw PluginException(pluginError(PluginError.CODE_NEEDS_SETUP, authMessage, "missing user", true))
        return ItchUser(
            id = user.optLong("id", 0L),
            username = user.optString("username", ""),
            displayName = user.optString("display_name", ""),
        )
    }

    /**
     * Fetches the authenticated user's owned keys, collections and creator games, deduplicated by
     * stable itch.io game ID (preserving `download_key_id` when present). When the user's personal
     * library is empty, surfaces free Windows games/demos from `/search/games` so new accounts can
     * immediately browse and install.
     */
    fun fetchLibrary(): List<ItchGame> {
        val byId = LinkedHashMap<Long, ItchGame>()
        for (page in 1..MAX_PAGES) {
            val json = getJson("/profile/owned-keys?page=$page")
            val arr = json.optJSONArray("owned_keys") ?: break
            if (arr.length() == 0) break
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val keyId = entry.optLong("id", 0L).takeIf { it > 0L }
                val gameObj = entry.optJSONObject("game") ?: continue
                val game = parseGame(gameObj, downloadKeyId = keyId) ?: continue
                byId.putIfAbsent(game.id, game)
            }
            val perPage = json.optInt("per_page", DEFAULT_ITCH_PAGE_SIZE)
            if (arr.length() < perPage) break
        }
        // Collections (how itch.io players bookmark free games into their library).
        runCatching { getJson("/profile/collections") }.getOrNull()?.optJSONArray("collections")?.let { cols ->
            for (i in 0 until minOf(cols.length(), MAX_COLLECTIONS)) {
                val colId = cols.optJSONObject(i)?.optLong("id", 0L) ?: continue
                if (colId <= 0L) continue
                val colGames = runCatching { getJson("/collections/$colId/collection-games") }
                    .getOrNull()
                    ?.optJSONArray("collection_games")
                    ?: continue
                for (j in 0 until colGames.length()) {
                    val gameObj = colGames.optJSONObject(j)?.optJSONObject("game") ?: continue
                    val game = parseGame(gameObj, downloadKeyId = null) ?: continue
                    byId.putIfAbsent(game.id, game)
                }
            }
        }
        // Creator's own uploaded games.
        runCatching { getJson("/profile/games") }.getOrNull()?.optJSONArray("games")?.let { arr ->
            for (i in 0 until arr.length()) {
                val game = arr.optJSONObject(i)?.let { parseGame(it, downloadKeyId = null) } ?: continue
                byId.putIfAbsent(game.id, game)
            }
        }
        // Brand-new account with empty library: surface free Windows games/demos so store isn't blank.
        if (byId.isEmpty()) {
            val featured = runCatching { searchGames("demo", page = 1, ownedKeyByGameId = emptyMap()).first }
                .getOrDefault(emptyList())
                .filter { it.pWindows && !it.requiresPurchase }
            featured.forEach { byId.putIfAbsent(it.id, it) }
        }
        return byId.values.toList()
    }

    /** Searches itch.io games matching [query] via `/search/games`, filtering out non-game asset packs. */
    fun searchGames(
        query: String,
        page: Int = 1,
        ownedKeyByGameId: Map<Long, Long> = emptyMap(),
    ): Pair<List<ItchGame>, Boolean> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList<ItchGame>() to false
        val json = getJson("/search/games?query=${encode(clean)}&page=${page.coerceAtLeast(1)}")
        val arr = json.optJSONArray("games") ?: return emptyList<ItchGame>() to false
        val out = ArrayList<ItchGame>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val game = parseGame(obj, downloadKeyId = null) ?: continue
            if (game.classification.isNotEmpty() && game.classification != "game") continue
            val ownedKey = ownedKeyByGameId[game.id]
            out += if (ownedKey != null) game.copy(downloadKeyId = ownedKey) else game
        }
        val perPage = json.optInt("per_page", DEFAULT_ITCH_PAGE_SIZE)
        val hasMore = arr.length() >= perPage && page < MAX_SEARCH_PAGES
        return out to hasMore
    }

    fun fetchGame(gameId: Long, downloadKeyId: Long?): ItchGame? {
        return try {
            val json = getJson("/games/$gameId")
            val obj = json.optJSONObject("game") ?: return null
            parseGame(obj, downloadKeyId = downloadKeyId)
        } catch (e: PluginException) {
            if (e.error.code == PluginError.CODE_NOT_FOUND) null else throw e
        }
    }

    fun fetchUploads(gameId: Long, downloadKeyId: Long?): List<ItchUpload> {
        val query = downloadKeyId?.let { "?download_key_id=${encode(it.toString())}" }.orEmpty()
        val json = getJson("/games/$gameId/uploads$query")
        val arr = json.optJSONArray("uploads") ?: return emptyList()
        val out = ArrayList<ItchUpload>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optLong("id", 0L)
            if (id <= 0L) continue
            val traits = parseTraits(obj.optJSONArray("traits"))
            val build = obj.optJSONObject("build")
            out += ItchUpload(
                id = id,
                filename = obj.optString("filename", ""),
                displayName = obj.optString("display_name", obj.optString("displayName", "")),
                sizeBytes = obj.optLong("size", 0L),
                md5Hash = obj.optString("md5_hash", ""),
                updatedAt = obj.optString("updated_at", ""),
                channelName = obj.optString("channel_name", ""),
                buildId = build?.optLong("id", 0L) ?: obj.optLong("build_id", 0L),
                pWindows = obj.optBoolean("p_windows", false) || "p_windows" in traits,
            )
        }
        return out
    }

    /**
     * Resolves a temporary signed CDN download URL for [uploadId]. Handles both itch.io's JSON
     * `{"url":"..."}` response and a direct HTTP `302 Location` redirect.
     */
    fun resolveDownloadUrl(uploadId: Long, downloadKeyId: Long?): String {
        val query = downloadKeyId?.let { "?download_key_id=${encode(it.toString())}" }.orEmpty()
        val conn = openApiConnection("$normalizedBase/uploads/$uploadId/download$query", followRedirects = false)
        try {
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                if (!loc.isNullOrBlank()) return URL(conn.url, loc).toString()
            }
            val body = readBody(conn, code)
            checkHttpError(code, body)
            val json = parseJson(body)
            checkApiErrors(json)
            val url = json.optString("url", "")
            if (url.isBlank()) {
                throw PluginException(pluginError(PluginError.CODE_CORRUPT, networkMessage, "empty download url"))
            }
            return url
        } catch (e: PluginException) {
            throw e
        } catch (e: IOException) {
            throw PluginException(pluginError(PluginError.CODE_NETWORK, networkMessage, e.toString(), true), e)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Opens a streaming download (or artwork) connection, following up to 5 redirects while
     * stripping the itch.io Bearer token whenever redirecting away from the API host.
     */
    fun openDownload(
        url: String,
        rangeStart: Long = 0L,
        readTimeoutMs: Int = DOWNLOAD_READ_TIMEOUT_MS,
    ): DownloadStream {
        var current = URL(url)
        val apiHost = URL(normalizedBase).host
        for (hop in 0 until MAX_REDIRECTS) {
            val conn = (current.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = SYNC_TIMEOUT_MS
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", USER_AGENT)
                if (current.host.equals(apiHost, ignoreCase = true)) {
                    setRequestProperty("Authorization", "Bearer $apiKey")
                }
                if (rangeStart > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStart-")
                }
            }
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                conn.disconnect()
                throw PluginException(pluginError(PluginError.CODE_NETWORK, networkMessage, e.toString(), true), e)
            }
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) {
                    throw PluginException(
                        pluginError(PluginError.CODE_NETWORK, networkMessage, "redirect without Location", true),
                    )
                }
                current = URL(current, loc)
                continue
            }
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED || code == HttpURLConnection.HTTP_FORBIDDEN) {
                val body = readBody(conn, code)
                conn.disconnect()
                throw PluginException(pluginError(PluginError.CODE_NEEDS_SETUP, authMessage, "HTTP $code: $body", true))
            }
            if (code !in 200..299) {
                val body = readBody(conn, code)
                conn.disconnect()
                val errCode = if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    PluginError.CODE_NOT_FOUND
                } else {
                    PluginError.CODE_NETWORK
                }
                throw PluginException(pluginError(errCode, networkMessage, "HTTP $code: $body", code != 404))
            }
            val resumed = rangeStart > 0L && code == HttpURLConnection.HTTP_PARTIAL
            val contentLen = conn.contentLengthLong
            val total = parseContentRangeTotal(conn.getHeaderField("Content-Range"))
                ?: if (resumed && contentLen >= 0L) rangeStart + contentLen else contentLen
            return DownloadStream(
                input = conn.inputStream,
                totalBytes = total.coerceAtLeast(0L),
                resumed = resumed,
                connection = conn,
            )
        }
        throw PluginException(pluginError(PluginError.CODE_NETWORK, networkMessage, "too many redirects", true))
    }

    private fun getJson(path: String): JSONObject {
        val conn = openApiConnection("$normalizedBase$path", followRedirects = true)
        try {
            val code = conn.responseCode
            val body = readBody(conn, code)
            checkHttpError(code, body)
            val json = parseJson(body)
            checkApiErrors(json)
            return json
        } catch (e: PluginException) {
            throw e
        } catch (e: IOException) {
            throw PluginException(pluginError(PluginError.CODE_NETWORK, networkMessage, e.toString(), true), e)
        } finally {
            conn.disconnect()
        }
    }

    private fun openApiConnection(url: String, followRedirects: Boolean): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = followRedirects
            connectTimeout = SYNC_TIMEOUT_MS
            readTimeout = SYNC_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", USER_AGENT)
        }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
    }

    private fun checkHttpError(code: Int, body: String) {
        if (code in 200..299) return
        val errCode = when (code) {
            HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN -> PluginError.CODE_NEEDS_SETUP
            HttpURLConnection.HTTP_NOT_FOUND -> PluginError.CODE_NOT_FOUND
            else -> PluginError.CODE_NETWORK
        }
        val msg = if (errCode == PluginError.CODE_NEEDS_SETUP) authMessage else networkMessage
        throw PluginException(
            pluginError(
                errCode,
                msg,
                "HTTP $code: ${body.take(200)}",
                errCode != PluginError.CODE_NOT_FOUND,
            ),
        )
    }

    private fun parseJson(body: String): JSONObject = try {
        JSONObject(body)
    } catch (e: JSONException) {
        throw PluginException(pluginError(PluginError.CODE_CORRUPT, networkMessage, e.message))
    }

    private fun checkApiErrors(json: JSONObject) {
        val errors = json.optJSONArray("errors") ?: return
        if (errors.length() == 0) return
        val joined = (0 until errors.length()).joinToString("; ") { errors.optString(it) }
        val lower = joined.lowercase()
        val authError = lower.contains("invalid key") || lower.contains("unauthorized") ||
            lower.contains("expired") || lower.contains("scope")
        val code = if (authError) PluginError.CODE_NEEDS_SETUP else PluginError.CODE_UNKNOWN
        val msg = if (authError) authMessage else joined.ifBlank { networkMessage }
        throw PluginException(pluginError(code, msg, joined, retryable = true))
    }

    private fun parseGame(obj: JSONObject, downloadKeyId: Long?): ItchGame? {
        val id = obj.optLong("id", 0L)
        if (id <= 0L) return null
        val user = obj.optJSONObject("user")
        val dev = user?.optString("display_name", "")?.ifBlank { user.optString("username", "") }?.ifBlank { null }
        val traits = parseTraits(obj.optJSONArray("traits"))
        return ItchGame(
            id = id,
            title = obj.optString("title", ""),
            developer = dev,
            coverUrl = obj.optString("cover_url", "").ifBlank { null },
            stillCoverUrl = obj.optString("still_cover_url", "").ifBlank { null },
            pWindows = obj.optBoolean("p_windows", false) || "p_windows" in traits,
            downloadKeyId = downloadKeyId,
            summary = obj.optString("short_text", "").trim().ifBlank { null },
            storeUrl = obj.optString("url", "").trim().ifBlank { null },
            minPriceCents = obj.optInt("min_price", 0).coerceAtLeast(0),
            classification = obj.optString("classification", "game"),
        )
    }

    private fun parseTraits(arr: JSONArray?): Set<String> {
        if (arr == null || arr.length() == 0) return emptySet()
        val out = HashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "")
            if (s.isNotEmpty()) out += s
        }
        return out
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val slash = header.lastIndexOf('/')
        if (slash < 0) return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }

    private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")

    companion object {
        const val SYNC_TIMEOUT_MS = 7_500
        const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
        private const val MAX_REDIRECTS = 5
        private const val MAX_PAGES = 25
        private const val MAX_COLLECTIONS = 10
        private const val MAX_SEARCH_PAGES = 10
        private const val DEFAULT_ITCH_PAGE_SIZE = 50
        private const val USER_AGENT = "AmphoraItchPlugin/0.1"
    }
}
