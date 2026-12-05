package build.amphora.plugin.itch

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import build.amphora.plugin.ArtworkKind
import build.amphora.plugin.Capability
import build.amphora.plugin.CatalogFeed
import build.amphora.plugin.CatalogPage
import build.amphora.plugin.FileBroker
import build.amphora.plugin.GameSourcePluginService
import build.amphora.plugin.HostInfo
import build.amphora.plugin.InstallCallback
import build.amphora.plugin.InstallRequest
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.PluginInfo
import build.amphora.plugin.SourceGame
import build.amphora.plugin.pluginError
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Companion APK service exposing the signed-in user's itch.io library over Amphora Game Source
 * Plugin Protocol v1.0 (7 methods, zero Bundle, zero storage permissions).
 */
class ItchPluginService : GameSourcePluginService() {
    override val pluginId: String = PLUGIN_ID
    override val displayName: String get() = getString(R.string.plugin_name)
    override val implVersion: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "0.1.0" }
    override val capabilities: Int = Capability.CATALOG or Capability.INSTALL or Capability.SEARCH or Capability.FEEDS

    private val settings by lazy { ItchSettings(this) }
    private val installer by lazy { sharedInstaller(applicationContext) }

    override fun onHandshake(callerUid: Int, host: HostInfo): PluginInfo = PluginInfo().apply {
        val configured = settings.isConfigured
        state = if (configured) PluginInfo.STATE_READY else PluginInfo.STATE_NEEDS_SETUP
        accountName = if (configured) settings.accountName else null
        setupHint = if (configured) null else getString(R.string.setup_hint)
        // C5: Always offer setupIntent (even when READY) so the host has a permanent Account/Settings entry.
        val intent = Intent(this@ItchPluginService, ItchSetupActivity::class.java)
            .putExtra(ItchSetupActivity.EXTRA_CALLER_UID, callerUid)
        setupIntent = PendingIntent.getActivity(
            this@ItchPluginService,
            callerUid,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        feeds = BROWSE_CHANNELS.map { ch ->
            CatalogFeed().apply {
                id = ch.id
                label = getString(ch.labelRes)
            }
        }
    }

    override fun onListGames(callerUid: Int, pageToken: String?, pageSize: Int): CatalogPage {
        val games = cachedLibrary(forceRefresh = pageToken == null)
        val unsupported = getString(R.string.unsupported_no_windows)
        val paid: (String) -> String = { price -> getString(R.string.unsupported_paid, price) }
        return CatalogSlicer.slice(games.map { it.toSummary(unsupported, paid) }, pageToken, pageSize)
    }

    override fun onSearchGames(callerUid: Int, query: String, pageToken: String?, pageSize: Int): CatalogPage {
        val clean = query.trim()
        if (clean.isEmpty()) return onListGames(callerUid, pageToken, pageSize)
        val client = requireClient()
        val ownedKeys = synchronized(cacheLock) {
            cachedCatalog?.games?.mapNotNull { g -> g.downloadKeyId?.let { g.id to it } }?.toMap().orEmpty()
        }
        val itchPage = pageToken?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val (found, hasMore) = client.searchGames(clean, page = itchPage, ownedKeyByGameId = ownedKeys)
        rememberGames(found)
        val unsupported = getString(R.string.unsupported_no_windows)
        val paid: (String) -> String = { price -> getString(R.string.unsupported_paid, price) }
        val sliced = CatalogSlicer.slice(found.map { it.toSummary(unsupported, paid) }, null, pageSize)
        if (hasMore && sliced.nextPageToken == null) {
            sliced.nextPageToken = (itchPage + 1).toString()
        } else {
            sliced.nextPageToken = if (hasMore) (itchPage + 1).toString() else null
        }
        return sliced
    }

    override fun onListFeedGames(callerUid: Int, feedId: String, pageToken: String?, pageSize: Int): CatalogPage {
        val channel = BROWSE_CHANNELS.firstOrNull { it.id == feedId }
            ?: fail(PluginError.CODE_NOT_FOUND, R.string.error_unknown_game)
        val client = requireClient()
        val ownedKeys = synchronized(cacheLock) {
            cachedCatalog?.games?.mapNotNull { g -> g.downloadKeyId?.let { g.id to it } }?.toMap().orEmpty()
        }
        val pageNum = pageToken?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val (collected, hasMore) = client.fetchBrowseChannel(
            browsePath = channel.browsePath,
            fallbackQuery = channel.fallbackQuery,
            freeOnly = channel.freeOnly,
            page = pageNum,
            ownedKeyByGameId = ownedKeys,
        )
        rememberGames(collected)
        val unsupported = getString(R.string.unsupported_no_windows)
        val paid: (String) -> String = { price -> getString(R.string.unsupported_paid, price) }
        val sliced = CatalogSlicer.slice(collected.map { it.toSummary(unsupported, paid) }, null, pageSize)
        sliced.nextPageToken = if (hasMore) (pageNum + 1).toString() else null
        return sliced
    }

    override fun onGetGame(callerUid: Int, sourceGameId: String): SourceGame? {
        val gameId = sourceGameId.toLongOrNull() ?: return null
        val client = requireClient()
        val known = lookupKnownGame(gameId)
        val game = known ?: client.fetchGame(gameId, downloadKeyId = null) ?: return null
        rememberGames(listOf(game))
        val paid: (String) -> String = { price -> getString(R.string.unsupported_paid, price) }
        val unsupported = getString(R.string.unsupported_no_windows)
        if (game.requiresPurchase) {
            return game.toDetail(emptyList(), unsupported, paid)
        }
        val uploads = client.fetchUploads(game.id, game.downloadKeyId)
        return game.toDetail(uploads, unsupported, paid)
    }

    override fun onOpenArtwork(callerUid: Int, sourceGameId: String, kind: String): ParcelFileDescriptor? {
        if (kind != ArtworkKind.COVER && kind != ArtworkKind.ICON && kind != ArtworkKind.HERO) return null
        val gameId = sourceGameId.toLongOrNull() ?: return null
        val client = requireClient()
        val coverUrl = lookupKnownGame(gameId)?.preferredCoverUrl ?: return null
        // Returns the read end immediately (< 50 ms); network fetch runs on the pipe writer thread
        // and aborts cleanly on EPIPE if the host closes early (17 §3.3).
        return createArtworkPipe { out ->
            try {
                client.openDownload(coverUrl, readTimeoutMs = ItchApiClient.SYNC_TIMEOUT_MS).use { stream ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = stream.input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            } catch (_: IOException) {
                // Early host close (EPIPE) or transient artwork failure: exit cleanly.
            } catch (_: PluginException) {
                // Non-200 artwork URL: exit cleanly with empty stream.
            }
        }
    }

    override fun onStartInstall(callerUid: Int, req: InstallRequest, sink: FileBroker, cb: InstallCallback): String {
        val gameId = req.sourceGameId?.toLongOrNull()
            ?: fail(PluginError.CODE_NOT_FOUND, R.string.error_unknown_game)
        val uploadId = req.variantId?.toLongOrNull()
            ?: fail(PluginError.CODE_NOT_FOUND, R.string.error_unknown_game)
        val client = requireClient()
        val game = lookupKnownGame(gameId)
            ?: client.fetchGame(gameId, downloadKeyId = null)
            ?: fail(PluginError.CODE_NOT_FOUND, R.string.error_unknown_game)
        val uploads = client.fetchUploads(game.id, game.downloadKeyId)
        val upload = uploads.firstOrNull { it.id == uploadId }
            ?: fail(PluginError.CODE_NOT_FOUND, R.string.error_unknown_game)
        if (!upload.isWindowsRunnable) {
            fail(PluginError.CODE_UNSUPPORTED, R.string.error_unsupported_game)
        }
        return installer.start(callerUid, game, upload, req, sink, cb)
    }

    override fun onAttachInstall(callerUid: Int, installId: String, sink: FileBroker, cb: InstallCallback) =
        installer.attach(callerUid, installId, sink, cb)

    override fun onControlInstall(callerUid: Int, installId: String, action: Int) =
        installer.control(callerUid, installId, action)

    private fun requireClient(): ItchApiClient {
        val key = settings.apiKey ?: fail(PluginError.CODE_NEEDS_SETUP, R.string.error_needs_setup, retryable = true)
        return ItchApiClient(
            baseUrl = settings.apiBaseUrl,
            apiKey = key,
            authMessage = getString(R.string.error_needs_setup),
            networkMessage = getString(R.string.error_network),
        )
    }

    private fun cachedLibrary(forceRefresh: Boolean): List<ItchGame> {
        val key = settings.apiKey ?: fail(PluginError.CODE_NEEDS_SETUP, R.string.error_needs_setup, retryable = true)
        val base = settings.apiBaseUrl
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val snap = cachedCatalog
            if (!forceRefresh &&
                snap != null &&
                snap.apiKey == key &&
                snap.baseUrl == base &&
                now - snap.fetchedAtMs < CATALOG_TTL_MS
            ) {
                return snap.games
            }
        }
        val fresh = requireClient().fetchLibrary()
        synchronized(cacheLock) {
            cachedCatalog = CatalogSnapshot(key, base, now, fresh)
        }
        rememberGames(fresh)
        return fresh
    }

    private fun lookupKnownGame(gameId: Long): ItchGame? {
        synchronized(cacheLock) {
            cachedCatalog?.games?.firstOrNull { it.id == gameId }?.let { return it }
            knownById[gameId]?.let { return it }
        }
        return cachedLibrary(forceRefresh = false).firstOrNull { it.id == gameId }
    }

    private fun rememberGames(games: List<ItchGame>) = synchronized(cacheLock) {
        for (g in games) {
            val prev = knownById[g.id]
            if (prev == null || (prev.downloadKeyId == null && g.downloadKeyId != null)) {
                knownById[g.id] = g
            }
        }
        while (knownById.size > MAX_KNOWN_GAMES) {
            val oldest = knownById.keys.firstOrNull() ?: break
            knownById.remove(oldest)
        }
    }

    private fun fail(code: Int, messageRes: Int, retryable: Boolean = false): Nothing =
        throw PluginException(pluginError(code, getString(messageRes), retryable = retryable))

    private data class CatalogSnapshot(
        val apiKey: String,
        val baseUrl: String,
        val fetchedAtMs: Long,
        val games: List<ItchGame>,
    )

    private data class BrowseChannel(
        val id: String,
        val labelRes: Int,
        val browsePath: String,
        val fallbackQuery: String,
        val freeOnly: Boolean = false,
    )

    companion object {
        const val PLUGIN_ID = "io.itch"
        private const val CATALOG_TTL_MS = 60_000L

        private val BROWSE_CHANNELS = listOf(
            BrowseChannel("free", R.string.feed_free, "/games/free/platform-windows", "free", freeOnly = true),
            BrowseChannel("top_rated", R.string.feed_top_rated, "/games/top-rated/platform-windows", "demo"),
            BrowseChannel("newest", R.string.feed_newest, "/games/newest/platform-windows", "indie"),
            BrowseChannel("action", R.string.feed_action, "/games/genre-action/platform-windows", "action"),
            BrowseChannel("rpg", R.string.feed_rpg, "/games/genre-rpg/platform-windows", "rpg"),
            BrowseChannel("pixel", R.string.feed_pixel, "/games/platform-windows/tag-pixel-art", "pixel"),
        )
        private const val MAX_KNOWN_GAMES = 512

        private val cacheLock = Any()
        private var cachedCatalog: CatalogSnapshot? = null
        private val knownById = LinkedHashMap<Long, ItchGame>()

        private val executor = Executors.newCachedThreadPool { r ->
            Thread(r, "itch-install").apply { isDaemon = true }
        }
        private var shared: ItchInstaller? = null

        fun invalidateCatalogCache() = synchronized(cacheLock) {
            cachedCatalog = null
            knownById.clear()
        }

        fun isInstallRunning(installId: String): Boolean = shared?.isRunning(installId) == true

        @Synchronized
        internal fun sharedInstaller(context: Context): ItchInstaller = shared ?: ItchInstaller(
            executor = executor,
            store = InstallStore(File(context.filesDir, "installs.json")),
            clientProvider = {
                val s = ItchSettings(context)
                val key = s.apiKey
                    ?: throw PluginException(
                        pluginError(
                            PluginError.CODE_NEEDS_SETUP,
                            context.getString(R.string.error_needs_setup),
                            retryable = true,
                        ),
                    )
                ItchApiClient(
                    baseUrl = s.apiBaseUrl,
                    apiKey = key,
                    authMessage = context.getString(R.string.error_needs_setup),
                    networkMessage = context.getString(R.string.error_network),
                )
            },
            message = { code ->
                context.getString(
                    when (code) {
                        PluginError.CODE_NOT_FOUND -> R.string.error_unknown_install
                        PluginError.CODE_NEEDS_SETUP -> R.string.error_needs_setup
                        PluginError.CODE_NETWORK -> R.string.error_network
                        else -> R.string.error_io
                    },
                )
            },
            noExeMessage = { context.getString(R.string.error_no_exe) },
            anchor = object : TransferAnchor {
                override fun start(installId: String, title: String, estimatedBytes: Long, allowMetered: Boolean) =
                    ItchTransferJobService.startAnchor(context, installId, title, estimatedBytes, allowMetered)

                override fun stop(installId: String) = ItchTransferJobService.stopAnchor(context, installId)
            },
        ).also { shared = it }
    }
}
