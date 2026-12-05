package build.amphora.plugin.itch

import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.pluginError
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
     * stable itch.io game ID (preserving `download_key_id` when present).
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
        // itch.io's /search/games API currently caps results at page 1 (50 items).
        val hasMore = arr.length() >= perPage && page < MAX_SEARCH_PAGES && !normalizedBase.contains("api.itch.io")
        return out to hasMore
    }

    /**
     * Fetches a real multi-page browse slice (`36` per page, up to 50 pages) from one of itch.io's
     * 2-segment browse JSON feeds (e.g. `/games/free/platform-windows`, `/games/top-rated/platform-windows`).
     *
     * If running against a non-production/mock host, OR if itch.io/Cloudflare ever rejects or fails
     * the web browse route (e.g. 403 challenge / 429 / network error), silently falls back to the
     * official authenticated `api.itch.io/search/games` endpoint so the feed never breaks.
     */
    fun fetchBrowseChannel(
        browsePath: String,
        fallbackQuery: String,
        freeOnly: Boolean = false,
        page: Int = 1,
        ownedKeyByGameId: Map<Long, Long> = emptyMap(),
    ): Pair<List<ItchGame>, Boolean> {
        if (!normalizedBase.contains("api.itch.io")) {
            val (found, more) = searchGames(fallbackQuery, page = page, ownedKeyByGameId = ownedKeyByGameId)
            val filtered = found.filter { it.pWindows && (!freeOnly || !it.requiresPurchase) }
            return filtered to more
        }
        val p = page.coerceAtLeast(1)
        val url = "https://itch.io$browsePath?page=$p&format=json"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = SYNC_TIMEOUT_MS
            readTimeout = SYNC_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val code = conn.responseCode
            val body = readBody(conn, code)
            if (code in 200..299) {
                val json = parseJson(body)
                val html = json.optString("content", "")
                val numItems = json.optInt("num_items", 0)
                val games = parseBrowseHtml(html, ownedKeyByGameId)
                if (games.isNotEmpty() || p > 1) {
                    val hasMore = numItems >= 36 && games.isNotEmpty() && p < MAX_BROWSE_PAGES
                    return games to hasMore
                }
            }
        } catch (_: Exception) {
            // Fall through to official api.itch.io search fallback below.
        } finally {
            conn.disconnect()
        }
        // Page > 1 fallback stops cleanly rather than repeating page 1 search results.
        if (p > 1) return emptyList<ItchGame>() to false
        val (found, _) = searchGames(fallbackQuery, page = 1, ownedKeyByGameId = ownedKeyByGameId)
        val filtered = found.filter { it.pWindows && (!freeOnly || !it.requiresPurchase) }
        return filtered to false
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

    internal fun parseBrowseHtml(html: String, ownedKeyByGameId: Map<Long, Long>): List<ItchGame> {
        val starts = RE_CELL_OPEN.findAll(html).toList()
        val out = ArrayList<ItchGame>(starts.size)
        val seen = HashSet<Long>()
        for (i in starts.indices) {
            val openMatch = starts[i]
            val endIdx = if (i + 1 < starts.size) starts[i + 1].range.first else html.length
            val cell = html.substring(openMatch.range.first, endIdx)
            val id = RE_GAME_ID.find(openMatch.value)?.groupValues?.get(1)?.toLongOrNull() ?: continue
            if (!seen.add(id)) continue
            val titleTag = RE_TITLE_TAG.find(cell) ?: continue
            val title = unescapeHtml(titleTag.groupValues[1]).replace("\u200B", "").trim()
            if (title.isEmpty()) continue
            val storeUrl = (RE_HREF.find(titleTag.value) ?: RE_THUMB_HREF.find(cell))
                ?.groupValues?.get(1)?.let(::unescapeHtml)
            val coverUrl = (RE_LAZY_SRC.find(cell) ?: RE_IMG_SRC.find(cell))
                ?.groupValues?.get(1)?.let(::unescapeHtml)
            val summary = RE_TEXT.find(cell)?.groupValues?.get(1)?.let(::unescapeHtml)?.trim()?.ifEmpty { null }
            val author = RE_AUTHOR.find(cell)?.groupValues?.get(1)?.let(::unescapeHtml)?.trim()?.ifEmpty { null }
            val priceCents = RE_PRICE.find(cell)?.groupValues?.get(1)?.let(::parsePriceCents) ?: 0
            out += ItchGame(
                id = id,
                title = title,
                developer = author,
                coverUrl = coverUrl,
                stillCoverUrl = null,
                pWindows = true,
                downloadKeyId = ownedKeyByGameId[id],
                summary = summary,
                storeUrl = storeUrl,
                minPriceCents = priceCents,
                classification = "game",
            )
        }
        return out
    }

    private fun parsePriceCents(raw: String): Int {
        val cleaned = raw.trim().replace(",", "")
        val match = RE_PRICE_NUMBER.find(cleaned) ?: return 0
        val value = match.value.toDoubleOrNull() ?: return 0
        return kotlin.math.round(value * 100.0).toInt().coerceAtLeast(0)
    }

    private fun unescapeHtml(raw: String): String {
        val decoded = RE_NUMERIC_ENTITY.replace(raw) { m ->
            val hex = m.groupValues[1]
            val dec = m.groupValues[2]
            val cp = if (hex.isNotEmpty()) hex.toIntOrNull(16) else dec.toIntOrNull(10)
            if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else m.value
        }
        return decoded
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
    }

    companion object {
        const val SYNC_TIMEOUT_MS = 7_500
        const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
        private const val MAX_REDIRECTS = 5
        private const val MAX_PAGES = 25
        private const val MAX_COLLECTIONS = 10
        private const val MAX_SEARCH_PAGES = 20
        private const val MAX_BROWSE_PAGES = 50
        private const val DEFAULT_ITCH_PAGE_SIZE = 50
        private const val USER_AGENT = "AmphoraItchPlugin/0.1"

        private val RE_CELL_OPEN = Regex("""<div\b[^>]*\bclass="game_cell\b[^>]*>""")
        private val RE_GAME_ID = Regex("""\bdata-game_id="(\d+)"""")
        private val RE_TITLE_TAG = Regex("""<a\b[^>]*\bclass="title game_link"[^>]*>([^<]+)</a>""")
        private val RE_HREF = Regex("""\bhref="(https://[^"]+)"""")
        private val RE_THUMB_HREF = Regex("""<a\b[^>]*\bclass="thumb_link game_link"[^>]*\bhref="(https://[^"]+)"""")
        private val RE_LAZY_SRC = Regex("""\bdata-lazy_src="(https://[^"]+)"""")
        private val RE_IMG_SRC = Regex("""\bsrc="(https://img\.itch\.zone/[^"]+)"""")
        private val RE_TEXT = Regex("""\bclass="game_text"[^>]*>([^<]+)</div>""")
        private val RE_AUTHOR = Regex("""\bclass="game_author"[^>]*><a\b[^>]*>([^<]+)</a>""")
        private val RE_PRICE = Regex("""\bclass="price_value"[^>]*>([^<]+)<""")
        private val RE_PRICE_NUMBER = Regex("""\d+(?:\.\d{1,2})?""")
        private val RE_NUMERIC_ENTITY = Regex("""&#(?:x([0-9a-fA-F]+)|(\d+));""")
    }
}
