package build.amphora.plugin.itch

import build.amphora.plugin.FileBroker
import build.amphora.plugin.FileListPage
import build.amphora.plugin.FileStat
import build.amphora.plugin.IFileBroker
import build.amphora.plugin.IInstallCallback
import build.amphora.plugin.InstallAction
import build.amphora.plugin.InstallCallback
import build.amphora.plugin.InstallProgress
import build.amphora.plugin.InstallRequest
import build.amphora.plugin.InstallState
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.SourceGame
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ItchPluginTest {
    @get:Rule val tmp = TemporaryFolder()

    private val servers = mutableListOf<HttpServer>()
    private val executor = Executors.newCachedThreadPool()

    @After
    fun tearDown() {
        servers.forEach { it.stop(0) }
        executor.shutdownNow()
    }

    @Test
    fun `ExePicker filters crash handlers and prefers shallow title match`() {
        val picked = ExePicker.pick(
            "Celeste Classic",
            listOf(
                ExeCandidate("UnityCrashHandler64.exe", 900_000),
                ExeCandidate("Redist/vcredist_x64.exe", 2_000_000),
                ExeCandidate("unins000.exe", 500_000),
                ExeCandidate("bin/helper.exe", 50_000),
                ExeCandidate("CelesteClassic.exe", 300_000),
                ExeCandidate("config.exe", 400_000),
            ),
        )
        assertEquals(3, picked.size)
        assertEquals("CelesteClassic.exe", picked[0].exeRelPath)
        assertTrue(picked[0].primary)
        assertEquals(1, picked.count { it.primary })
        assertNull(picked[0].workingDirRel)
        assertEquals("bin", picked.first { it.exeRelPath == "bin/helper.exe" }.workingDirRel)
    }

    @Test
    fun `CatalogSlicer paginates deterministically and enforces 64 KB budget`() {
        val games = (1..40).map { i ->
            SourceGame().apply {
                sourceGameId = i.toString()
                title = "Game $i " + "X".repeat(1200)
                variants = emptyList()
            }
        }
        fun walk(size: Int): List<String> {
            val ids = mutableListOf<String>()
            var token: String? = null
            do {
                val page = CatalogSlicer.slice(games, token, size)
                assertTrue(page.games.size <= size)
                ids += page.games.map { it.sourceGameId }
                token = page.nextPageToken
            } while (token != null)
            return ids
        }
        val small = walk(2)
        val full = walk(50)
        assertEquals(40, small.size)
        assertEquals(small, full)
        // With ~2.5 KB per game, a page of 50 must split below the 64 KB Binder cap.
        val firstFull = CatalogSlicer.slice(games, null, 50)
        assertTrue(firstFull.games.size < 40)
        assertNotNull(firstFull.nextPageToken)
    }

    @Test
    fun `ItchApiClient handles auth C3, pagination, uploads and Range downloads`() {
        val zipBytes = buildZip(mapOf("Game.exe" to ByteArray(4096) { 0x4D }))
        val rangeHeaders = CopyOnWriteArrayList<String>()
        val server = startServer { s ->
            s.createContext("/profile") { ex ->
                if (ex.requestHeaders.getFirst("Authorization") != "Bearer good-key") {
                    respond(ex, 401, """{"errors":["invalid key"]}""")
                } else {
                    respond(ex, 200, """{"user":{"id":7,"username":"sky","display_name":"Sky"}}""")
                }
            }
            s.createContext("/profile/owned-keys") { ex ->
                val page = ex.requestURI.rawQuery.orEmpty().substringAfter("page=", "1").toInt()
                if (page == 1) {
                    respond(
                        ex,
                        200,
                        """{"per_page":1,"owned_keys":[{"id":99,"game_id":10,"game":{"id":10,"title":"Demo","p_windows":true,"cover_url":"http://127.0.0.1/c.png","user":{"display_name":"Dev"}}}]}""",
                    )
                } else {
                    respond(ex, 200, """{"per_page":1,"owned_keys":[]}""")
                }
            }
            s.createContext("/profile/games") { ex ->
                respond(
                    ex,
                    200,
                    """{"games":[{"id":10,"title":"Demo","p_windows":true},{"id":20,"title":"MacOnly","p_windows":false}]}""",
                )
            }
            s.createContext("/games/10/uploads") { ex ->
                assertEquals("download_key_id=99", ex.requestURI.rawQuery)
                respond(
                    ex,
                    200,
                    """{"uploads":[
                        {"id":101,"filename":"demo-mac.dmg","display_name":"macOS","size":100,"p_windows":false},
                        {"id":102,"filename":"demo-win.zip","display_name":"Windows","size":${zipBytes.size},"md5_hash":"abc123","traits":["p_windows"]}
                    ]}""",
                )
            }
            s.createContext("/uploads/102/download") { ex ->
                val url = "http://127.0.0.1:${s.address.port}/cdn/demo-win.zip"
                respond(ex, 200, """{"url":"$url"}""")
            }
            s.createContext("/cdn/demo-win.zip") { ex ->
                val range = ex.requestHeaders.getFirst("Range")
                if (range != null) rangeHeaders += range
                val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                val slice = zipBytes.copyOfRange(start, zipBytes.size)
                if (start > 0) {
                    ex.responseHeaders.add("Content-Range", "bytes $start-${zipBytes.size - 1}/${zipBytes.size}")
                    ex.sendResponseHeaders(206, slice.size.toLong())
                } else {
                    ex.sendResponseHeaders(200, slice.size.toLong())
                }
                ex.responseBody.use { it.write(slice) }
            }
        }
        val base = "http://127.0.0.1:${server.address.port}"

        // C3: invalid key MUST map to CODE_NEEDS_SETUP, never CODE_NETWORK.
        val badClient = ItchApiClient(base, "bad-key")
        val authErr = assertThrows(PluginException::class.java) { badClient.fetchProfile() }
        assertEquals(PluginError.CODE_NEEDS_SETUP, authErr.error.code)
        assertTrue(authErr.error.retryable)

        val client = ItchApiClient(base, "good-key")
        assertEquals("Sky", client.fetchProfile().label)

        val library = client.fetchLibrary()
        assertEquals(listOf(10L, 20L), library.map { it.id })
        assertEquals(99L, library[0].downloadKeyId)

        val uploads = client.fetchUploads(10L, 99L)
        val detail = library[0].toDetail(uploads, "No Windows")
        assertNull(detail.unsupportedReason)
        assertEquals(1, detail.variants.size)
        assertEquals("102:abc123", detail.variants.single().buildToken)
        assertTrue(detail.variants.single().isDefault)

        val dlUrl = client.resolveDownloadUrl(102L, 99L)
        client.openDownload(dlUrl, rangeStart = 128L).use { stream ->
            assertTrue(stream.resumed)
            assertEquals(zipBytes.size.toLong(), stream.totalBytes)
            assertEquals(zipBytes.size - 128, stream.input.readBytes().size)
        }
        assertEquals(listOf("bytes=128-"), rangeHeaders)
    }

    @Test
    fun `ItchApiClient fetches collections, searches games and marks unowned paid titles`() {
        val server = startServer { s ->
            s.createContext("/profile/owned-keys") { ex ->
                respond(ex, 200, """{"owned_keys":{},"per_page":50,"page":1}""")
            }
            s.createContext("/profile/collections") { ex ->
                respond(ex, 200, """{"collections":[{"id":77,"title":"Free Favorites"}]}""")
            }
            s.createContext("/collections/77/collection-games") { ex ->
                respond(
                    ex,
                    200,
                    """{"collection_games":[{"game":{"id":301,"title":"Collected Free","short_text":"Cute indie","url":"https://dev.itch.io/free","min_price":0,"traits":["p_windows"]}}]}""",
                )
            }
            s.createContext("/profile/games") { ex -> respond(ex, 200, """{"games":{}}""") }
            s.createContext("/search/games") { ex ->
                respond(
                    ex,
                    200,
                    """{"page":1,"per_page":50,"games":[
                        {"id":401,"title":"Free Hit","short_text":"Free platformer","url":"https://dev.itch.io/hit","min_price":0,"classification":"game","traits":["p_windows"]},
                        {"id":402,"title":"Paid Hit","short_text":"Great RPG","url":"https://dev.itch.io/paid","min_price":1999,"classification":"game","traits":["p_windows"]},
                        {"id":403,"title":"Sprite Pack","short_text":"Assets","url":"https://dev.itch.io/pack","min_price":0,"classification":"assets","traits":["p_windows"]}
                    ]}""",
                )
            }
        }
        val client = ItchApiClient("http://127.0.0.1:${server.address.port}", "k")

        val lib = client.fetchLibrary()
        assertEquals(listOf(301L), lib.map { it.id })
        assertEquals("Cute indie", lib.single().summary)
        assertEquals("https://dev.itch.io/free", lib.single().storeUrl)

        val (found, hasMore) = client.searchGames("hit")
        assertFalse(hasMore)
        // Asset pack (#403) is filtered out; #401 free is owned & installable, #402 paid is unowned with priceLabel.
        assertEquals(listOf(401L, 402L), found.map { it.id })
        val freeSummary = found[0].toSummary("No Windows")
        val paidSummary = found[1].toSummary("No Windows")
        assertTrue(freeSummary.owned)
        assertNull(freeSummary.priceLabel)
        assertNull(freeSummary.unsupportedReason)
        assertFalse(paidSummary.owned)
        assertEquals("$19.99", paidSummary.priceLabel)
        assertNull(paidSummary.unsupportedReason)
        assertEquals("https://dev.itch.io/paid", paidSummary.storeUrl)

        val paidDetail = found[1].toDetail(emptyList(), "No Windows")
        assertFalse(paidDetail.owned)
        assertEquals("$19.99", paidDetail.priceLabel)
        assertNull(paidDetail.unsupportedReason)
        assertTrue(paidDetail.variants.isEmpty())
    }

    @Test
    fun `parseBrowseHtml extracts free and paid cards, prices, entities and dedups`() {
        val html = """
            <div dir="auto" data-game_id="1001" class="game_cell has_cover">
              <a class="thumb_link game_link" href="https://dev1.itch.io/grave">
                <img data-lazy_src="https://img.itch.zone/a.png" />
              </a>
              <a href="https://dev1.itch.io/grave" class="title game_link">&#x200B;Gravekeeper&#039;s &amp; Friends</a>
              <div class="game_text">Climb &quot;Mt. &#x27;Madeline&#x27;&quot;</div>
              <div class="game_author"><a href="https://dev1.itch.io">EXOK &amp; Co</a></div>
            </div>
            <div dir="auto" class="game_cell has_cover" data-game_id="1002">
              <a class="thumb_link game_link" href="https://dev2.itch.io/paid">
                <img class="lazy_loaded" src="https://img.itch.zone/b.jpg" />
              </a>
              <div class="price_value">$2.99</div>
              <a class="title game_link" href="https://dev2.itch.io/paid">Paid Indie</a>
              <div class="game_text">Worth it &lt;ok&gt;</div>
              <div class="game_author"><a href="https://dev2.itch.io">IndieDev</a></div>
            </div>
            <div data-game_id="1003" class="game_cell has_cover">
              <div class="price_value">$5</div>
              <a href="https://dev3.itch.io/owned" class="title game_link">Owned Paid</a>
            </div>
            <div class="game_cell has_cover" data-game_id="1001">
              <a href="https://dev1.itch.io/grave" class="title game_link">Duplicate</a>
            </div>
        """.trimIndent()
        val client = ItchApiClient("https://api.itch.io", "k")
        val games = client.parseBrowseHtml(html, ownedKeyByGameId = mapOf(1003L to 88L))

        assertEquals(3, games.size)
        assertEquals("Gravekeeper's & Friends", games[0].title)
        assertEquals("EXOK & Co", games[0].developer)
        assertEquals("Climb \"Mt. 'Madeline'\"", games[0].summary)
        assertEquals("https://dev1.itch.io/grave", games[0].storeUrl)
        assertEquals("https://img.itch.zone/a.png", games[0].coverUrl)
        assertFalse(games[0].requiresPurchase)

        assertEquals("Paid Indie", games[1].title)
        assertEquals(299, games[1].minPriceCents)
        assertTrue(games[1].requiresPurchase)
        assertEquals("https://dev2.itch.io/paid", games[1].storeUrl)
        assertEquals("https://img.itch.zone/b.jpg", games[1].coverUrl)

        assertEquals(500, games[2].minPriceCents)
        assertEquals(88L, games[2].downloadKeyId)
        assertFalse(games[2].requiresPurchase)
    }

    @Test
    fun `installer downloads zip, extracts safely, verifies, and resumes across plugin restart`() {
        val zipBytes = buildZip(
            mapOf(
                "Game/Demo.exe" to ByteArray(64 * 1024) { (it % 251).toByte() },
                "Game/Data/level.pak" to ByteArray(32 * 1024) { 0x5A },
                "../../evil.exe" to ByteArray(128) { 0x01 },
            ),
        )
        val rangeCalls = AtomicInteger()
        val failMidFirst = AtomicBoolean(true)
        val server = startServer { s ->
            s.createContext("/uploads/500/download") { ex ->
                respond(ex, 200, """{"url":"http://127.0.0.1:${s.address.port}/cdn/game.zip"}""")
            }
            s.createContext("/cdn/game.zip") { ex ->
                val range = ex.requestHeaders.getFirst("Range")
                val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                if (start > 0) rangeCalls.incrementAndGet()
                val slice = zipBytes.copyOfRange(start, zipBytes.size)
                if (start > 0) {
                    ex.responseHeaders.add("Content-Range", "bytes $start-${zipBytes.size - 1}/${zipBytes.size}")
                    ex.sendResponseHeaders(206, slice.size.toLong())
                } else {
                    ex.sendResponseHeaders(200, slice.size.toLong())
                }
                ex.responseBody.use { out ->
                    if (failMidFirst.compareAndSet(true, false)) {
                        // Deliver half the zip then cut the socket to simulate mid-transfer interruption.
                        out.write(slice, 0, slice.size / 2)
                        out.flush()
                    } else {
                        out.write(slice)
                    }
                }
            }
        }
        val base = "http://127.0.0.1:${server.address.port}"
        val client = ItchApiClient(base, "k")
        val gameDir = tmp.newFolder("game-root")
        val storeFile = File(tmp.newFolder("plugin-state"), "installs.json")
        val store = InstallStore(storeFile)
        val broker = LocalBroker(gameDir)
        val game = ItchGame(10L, "Demo", "Dev", null, null, true, 99L)
        val upload = ItchUpload(500L, "demo.zip", "Win", zipBytes.size.toLong(), "md5v1", "", "", 0L, true)

        // 1) Simulate interrupted download (e.g. plugin process killed after partial write).
        val firstInstaller = ItchInstaller(executor, store, { client }, { "err-$it" }, { "no-exe" }, broker)
        val firstCb = TestCallback()
        val req = InstallRequest().apply {
            sourceGameId = "10"
            variantId = "500"
            locale = "en-US"
        }
        val id = firstInstaller.start(1000, game, upload, req, broker.asFileBroker(), firstCb.asCallback())
        // Wait for the truncated first attempt to finish (either FAILED or partial file written).
        firstCb.awaitTerminal()
        assertTrue(File(gameDir, ItchInstaller.PART_ARCHIVE).length() > 0L)

        // Simulate plugin process restart by creating a brand-new installer on the same InstallStore
        // and marking the persisted record non-terminal (as if am kill hit right before FAILED).
        val saved = store.readAll().single { it.installId == id }
        store.upsert(saved.copy(status = InstallState.STATUS_RUNNING, errorCode = null, errorUserMessage = null))

        val restartedInstaller = ItchInstaller(executor, store, { client }, { "err-$it" }, { "no-exe" }, broker)
        // UID isolation: caller 2000 cannot attach caller 1000's task.
        val foreign = assertThrows(PluginException::class.java) {
            restartedInstaller.attach(2000, id, broker.asFileBroker(), TestCallback().asCallback())
        }
        assertEquals(PluginError.CODE_NOT_FOUND, foreign.error.code)

        // Caller 1000 attaches: resumes via HTTP Range from the existing .part file and finishes!
        val resumeCb = TestCallback()
        restartedInstaller.attach(1000, id, broker.asFileBroker(), resumeCb.asCallback())
        val done = resumeCb.awaitTerminal()
        assertEquals(InstallState.STATUS_DONE, done.status)
        assertTrue("Expected HTTP Range resume", rangeCalls.get() >= 1)
        assertFalse(File(gameDir, ItchInstaller.PART_ARCHIVE).exists())
        assertTrue(File(gameDir, "Game/Demo.exe").isFile)
        assertFalse("Zip Slip file must not exist", File(gameDir.parentFile, "evil.exe").exists())
        assertEquals("Game/Demo.exe", done.result!!.launchTargets.single().exeRelPath)

        // 2) Verify=true restores a deleted primary exe.
        assertTrue(File(gameDir, "Game/Demo.exe").delete())
        val repairCb = TestCallback()
        val repairId = restartedInstaller.start(
            1000,
            game,
            upload,
            InstallRequest().apply {
                sourceGameId = "10"
                variantId = "500"
                installedToken = upload.buildToken
                verify = true
                locale = "en-US"
            },
            broker.asFileBroker(),
            repairCb.asCallback(),
        )
        assertEquals(InstallState.STATUS_DONE, repairCb.awaitTerminal().status)
        assertTrue(File(gameDir, "Game/Demo.exe").isFile)

        // 3) Fast convergence skips download when installedToken matches and verify=false.
        val fastCb = TestCallback()
        val fastId = restartedInstaller.start(
            1000,
            game,
            upload,
            InstallRequest().apply {
                sourceGameId = "10"
                variantId = "500"
                installedToken = upload.buildToken
                verify = false
                locale = "en-US"
            },
            broker.asFileBroker(),
            fastCb.asCallback(),
        )
        assertEquals(InstallState.STATUS_DONE, fastCb.awaitTerminal().status)

        // 4) FORGET cleans up persisted state.
        listOf(id, repairId, fastId).forEach { restartedInstaller.control(1000, it, InstallAction.FORGET) }
        assertTrue(store.readAll().isEmpty())
    }

    @Test
    fun `installer honours PAUSE, RESUME and CANCEL mid-download`() {
        val payload = ByteArray(256 * 1024) { 0x4D }
        val server = startServer { s ->
            s.createContext("/uploads/777/download") { ex ->
                respond(ex, 200, """{"url":"http://127.0.0.1:${s.address.port}/cdn/slow.exe"}""")
            }
            s.createContext("/cdn/slow.exe") { ex ->
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { out ->
                    for (off in payload.indices step 8192) {
                        out.write(payload, off, minOf(8192, payload.size - off))
                        out.flush()
                        runCatching { Thread.sleep(25) }
                    }
                }
            }
        }
        val client = ItchApiClient("http://127.0.0.1:${server.address.port}", "k")
        val broker = LocalBroker(tmp.newFolder("slow-root"))
        val store = InstallStore(File(tmp.newFolder("slow-state"), "installs.json"))
        val installer = ItchInstaller(executor, store, { client }, { "err-$it" }, { "no-exe" }, broker)
        val cb = TestCallback()
        val game = ItchGame(20L, "Slow", "Dev", null, null, true, null)
        val upload = ItchUpload(777L, "slow.exe", "Slow", payload.size.toLong(), "m1", "", "", 0L, true)
        val id = installer.start(
            1000,
            game,
            upload,
            InstallRequest().apply {
                sourceGameId = "20"
                variantId = "777"
                locale = "en-US"
            },
            broker.asFileBroker(),
            cb.asCallback(),
        )
        cb.awaitStatus(InstallState.STATUS_RUNNING)
        installer.control(1000, id, InstallAction.PAUSE)
        cb.awaitStatus(InstallState.STATUS_PAUSED)
        installer.control(1000, id, InstallAction.RESUME)
        installer.control(1000, id, InstallAction.CANCEL)
        assertEquals(InstallState.STATUS_CANCELLED, cb.awaitTerminal().status)
    }

    private fun startServer(configure: (HttpServer) -> Unit): HttpServer {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        configure(s)
        s.executor = executor
        s.start()
        servers += s
        return s
    }

    private fun respond(ex: com.sun.net.httpserver.HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun buildZip(files: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in files) {
                val entry = ZipEntry(name).apply { size = data.size.toLong() }
                zip.putNextEntry(entry)
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private class LocalBroker(private val root: File) : BrokerStreams {
        private val stub = object : IFileBroker.Stub() {
            override fun open(relPath: String, mode: Int) = error("use BrokerStreams in JVM unit tests")
            override fun rename(fromRel: String, toRel: String): Boolean {
                val src = resolve(fromRel)
                val dst = resolve(toRel)
                dst.parentFile?.mkdirs()
                return src.renameTo(dst)
            }
            override fun delete(relPath: String, recursive: Boolean): Boolean {
                val f = resolve(relPath)
                return if (recursive) f.deleteRecursively() else f.delete()
            }
            override fun stat(relPath: String): FileStat? {
                val f = resolve(relPath)
                if (!f.exists()) return null
                return FileStat().apply {
                    this.relPath = relPath
                    sizeBytes = if (f.isFile) f.length() else 0L
                    mtimeMs = f.lastModified()
                    isDir = f.isDirectory
                }
            }
            override fun list(relPath: String, pageToken: String?, pageSize: Int): FileListPage {
                val dir = if (relPath.isEmpty()) root else resolve(relPath)
                val children = dir.listFiles().orEmpty().sortedBy { it.name }.map { f ->
                    FileStat().apply {
                        this.relPath = f.relativeTo(root).invariantSeparatorsPath
                        sizeBytes = if (f.isFile) f.length() else 0L
                        mtimeMs = f.lastModified()
                        isDir = f.isDirectory
                    }
                }
                return FileListPage().apply {
                    entries = children
                    nextPageToken = null
                }
            }
            override fun allocatableBytes(): Long = root.usableSpace
        }

        fun asFileBroker(): FileBroker = FileBroker(stub)

        override fun openWriteAt(sink: FileBroker, relPath: String, offset: Long): OutputStream {
            val f = resolve(relPath)
            f.parentFile?.mkdirs()
            val raf = RandomAccessFile(f, "rw")
            raf.setLength(offset.coerceAtLeast(0L))
            raf.seek(offset.coerceAtLeast(0L))
            return object : OutputStream() {
                override fun write(b: Int) = raf.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = raf.write(b, off, len)
                override fun close() = raf.close()
            }
        }

        override fun openRead(sink: FileBroker, relPath: String): InputStream = FileInputStream(resolve(relPath))

        private fun resolve(relPath: String): File = File(root, relPath)
    }

    private class TestCallback {
        val states = CopyOnWriteArrayList<InstallState>()
        val progress = CopyOnWriteArrayList<InstallProgress>()
        private val terminalLatch = CountDownLatch(1)

        @Volatile private var terminal: InstallState? = null

        fun asCallback(): InstallCallback = InstallCallback(
            object : IInstallCallback.Stub() {
                override fun onProgress(p: InstallProgress) {
                    progress += p
                }
                override fun onState(s: InstallState) {
                    states += s
                    if (s.status == InstallState.STATUS_DONE ||
                        s.status == InstallState.STATUS_FAILED ||
                        s.status == InstallState.STATUS_CANCELLED
                    ) {
                        terminal = s
                        terminalLatch.countDown()
                    }
                }
            },
        )

        fun awaitTerminal(timeoutSec: Long = 10): InstallState {
            assertTrue(
                "Timed out waiting for terminal state (seen: ${states.map {
                    it.status
                }})",
                terminalLatch.await(timeoutSec, TimeUnit.SECONDS),
            )
            return terminal!!
        }

        fun awaitStatus(status: Int, timeoutMs: Long = 5_000) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (states.any { it.status == status }) return
                Thread.sleep(10)
            }
            throw AssertionError("Timed out waiting for status $status (seen: ${states.map { it.status }})")
        }
    }
}
