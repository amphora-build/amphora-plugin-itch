package build.amphora.plugin.itch

import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import build.amphora.plugin.FileBroker
import build.amphora.plugin.InstallAction
import build.amphora.plugin.InstallCallback
import build.amphora.plugin.InstallProgress
import build.amphora.plugin.InstallRequest
import build.amphora.plugin.InstallResult
import build.amphora.plugin.InstallState
import build.amphora.plugin.LaunchTargetSpec
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.pluginError
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipInputStream
import kotlin.concurrent.withLock

/** Injectable I/O adapter over [FileBroker] so JVM unit tests run without Android ParcelFileDescriptor. */
internal interface BrokerStreams {
    fun openWriteAt(sink: FileBroker, relPath: String, offset: Long): OutputStream
    fun openRead(sink: FileBroker, relPath: String): InputStream
}

internal object AndroidBrokerStreams : BrokerStreams {
    private const val MODE_WRITE_CREATE =
        ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE
    private const val MODE_WRITE_TRUNCATE =
        ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE

    override fun openWriteAt(sink: FileBroker, relPath: String, offset: Long): OutputStream {
        val mode = if (offset <= 0L) MODE_WRITE_TRUNCATE else MODE_WRITE_CREATE
        val pfd = sink.open(relPath, mode)
        val out = ParcelFileDescriptor.AutoCloseOutputStream(pfd)
        if (offset > 0L) {
            val ch = out.channel
            ch.truncate(offset)
            ch.position(offset)
        }
        return out
    }

    override fun openRead(sink: FileBroker, relPath: String): InputStream =
        ParcelFileDescriptor.AutoCloseInputStream(sink.open(relPath, ParcelFileDescriptor.MODE_READ_ONLY))
}

internal interface TransferAnchor {
    fun start(installId: String, title: String, estimatedBytes: Long, allowMetered: Boolean)
    fun stop(installId: String)
}

internal object NoopTransferAnchor : TransferAnchor {
    override fun start(installId: String, title: String, estimatedBytes: Long, allowMetered: Boolean) = Unit
    override fun stop(installId: String) = Unit
}

/**
 * Resumable, convergent itch.io installer isolated by `(callerUid, installId)`.
 *
 * Every install is persisted to [store] so both host death (`DeadObjectException` ->
 * `STATUS_WAITING_HOST`) and plugin process death (`am kill` -> fresh `attachInstall`) resume
 * cleanly from the `.part` file already stored inside the host's `FileBroker` via HTTP `Range`.
 */
internal class ItchInstaller(
    private val executor: Executor,
    private val store: InstallStore,
    private val clientProvider: () -> ItchApiClient,
    private val message: (code: Int) -> String,
    private val noExeMessage: () -> String,
    private val streams: BrokerStreams = AndroidBrokerStreams,
    private val anchor: TransferAnchor = NoopTransferAnchor,
) {
    private val tasks = HashMap<Pair<Int, String>, Task>()

    fun start(
        callerUid: Int,
        game: ItchGame,
        upload: ItchUpload,
        req: InstallRequest,
        sink: FileBroker,
        cb: InstallCallback,
    ): String {
        val installId = "${game.sourceGameId}-${UUID.randomUUID().toString().substring(0, 8)}"
        val record = StoredInstall(
            callerUid = callerUid,
            installId = installId,
            sourceGameId = game.sourceGameId,
            variantId = upload.id.toString(),
            gameTitle = game.title,
            downloadKeyId = game.downloadKeyId,
            uploadId = upload.id,
            filename = upload.filename.ifBlank { "game-${upload.id}.zip" },
            buildToken = upload.buildToken,
            expectedBytes = upload.sizeBytes.coerceAtLeast(0L),
            verify = req.verify,
            status = InstallState.STATUS_QUEUED,
            bytesTotal = upload.sizeBytes.coerceAtLeast(0L),
        )
        store.upsert(record)
        val task = Task(record, req.installedToken, req.allowMetered, sink, cb)
        synchronized(tasks) { tasks[callerUid to installId] = task }
        anchor.start(installId, game.title, upload.sizeBytes, req.allowMetered)
        executor.execute(task::run)
        return installId
    }

    fun attach(callerUid: Int, installId: String, sink: FileBroker, cb: InstallCallback) {
        val live = synchronized(tasks) { tasks[callerUid to installId] }
        if (live != null) {
            live.attach(sink, cb)
            return
        }
        val persisted = store.readAll().firstOrNull { it.callerUid == callerUid && it.installId == installId }
            ?: throw PluginException(pluginError(PluginError.CODE_NOT_FOUND, message(PluginError.CODE_NOT_FOUND)))
        if (persisted.isTerminal) {
            cb.onState(persisted.toInstallState())
            return
        }
        // Plugin process was killed mid-transfer: recreate task and resume from .part inside sink.
        val resumed = Task(persisted, installedToken = null, allowMetered = true, sink = sink, cb = cb)
        synchronized(tasks) { tasks[callerUid to installId] = resumed }
        anchor.start(installId, persisted.gameTitle, persisted.expectedBytes, allowMetered = true)
        executor.execute(resumed::run)
    }

    fun control(callerUid: Int, installId: String, action: Int) {
        val live = synchronized(tasks) { tasks[callerUid to installId] }
        if (live != null) {
            live.control(action)
            if (action == InstallAction.FORGET) {
                synchronized(tasks) { tasks.remove(callerUid to installId) }
                store.remove(callerUid, installId)
                anchor.stop(installId)
            }
            return
        }
        val persisted = store.readAll().firstOrNull { it.callerUid == callerUid && it.installId == installId }
            ?: throw PluginException(pluginError(PluginError.CODE_NOT_FOUND, message(PluginError.CODE_NOT_FOUND)))
        when (action) {
            InstallAction.FORGET -> {
                store.remove(callerUid, installId)
                anchor.stop(installId)
            }
            InstallAction.CANCEL -> {
                if (!persisted.isTerminal) {
                    store.upsert(persisted.copy(status = InstallState.STATUS_CANCELLED))
                }
                anchor.stop(installId)
            }
            InstallAction.PAUSE, InstallAction.RESUME -> Unit
            else -> throw IllegalArgumentException("Unknown InstallAction $action")
        }
    }

    fun isRunning(installId: String): Boolean = synchronized(tasks) {
        tasks.values.any { it.id == installId && !it.isTerminal }
    }

    private inner class Task(
        initial: StoredInstall,
        private val installedToken: String?,
        private val allowMetered: Boolean,
        @Volatile private var sink: FileBroker,
        private var cb: InstallCallback,
    ) {
        val id: String = initial.installId
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private var record: StoredInstall = initial
        private var paused = false
        private var cancelled = false
        private var hostGone = false
        private var state: InstallState = initial.toInstallState()
        private val progress = InstallProgress().apply {
            installId = initial.installId
            bytesDone = initial.bytesDone
            bytesTotal = initial.bytesTotal
            filesDone = initial.filesDone
            filesTotal = initial.filesTotal
        }
        private val startedAt = System.nanoTime()

        val isTerminal: Boolean
            get() = lock.withLock { record.isTerminal }

        fun run() {
            try {
                val check = installedToken != null || record.verify
                val outcome = try {
                    val fastTargets = if (installedToken == record.buildToken && !record.verify) {
                        findInstalledTargets()
                    } else {
                        null
                    }
                    if (fastTargets != null) {
                        val totalSize = fastTargets.second
                        doneState(fastTargets.first, totalSize)
                    } else {
                        report(state(if (check) InstallState.STATUS_VERIFYING else InstallState.STATUS_RUNNING))
                        val (targets, totalSize) = downloadAndExtract(check)
                        doneState(targets, totalSize)
                    }
                } catch (_: CancellationException) {
                    state(InstallState.STATUS_CANCELLED)
                } catch (_: SecurityException) {
                    // Broker revoked by host during CANCEL.
                    state(InstallState.STATUS_CANCELLED)
                } catch (e: PluginException) {
                    state(InstallState.STATUS_FAILED).apply { error = e.error }
                } catch (e: IOException) {
                    state(InstallState.STATUS_FAILED).apply {
                        error =
                            pluginError(PluginError.CODE_NETWORK, message(PluginError.CODE_NETWORK), e.toString(), true)
                    }
                } catch (e: Exception) {
                    state(InstallState.STATUS_FAILED).apply {
                        error = pluginError(PluginError.CODE_IO, message(PluginError.CODE_IO), e.toString(), true)
                    }
                }
                report(outcome, persist = true)
            } finally {
                anchor.stop(id)
            }
        }

        fun attach(newSink: FileBroker, newCb: InstallCallback) = lock.withLock {
            sink = newSink
            cb = newCb
            hostGone = false
            changed.signalAll()
            if (progress.bytesDone > 0L || progress.filesDone > 0) {
                runCatching { cb.onProgress(snapshot()) }
            }
            runCatching { cb.onState(state) }
            Unit
        }

        fun control(action: Int) = lock.withLock {
            when (action) {
                InstallAction.PAUSE -> paused = true
                InstallAction.RESUME -> paused = false
                InstallAction.CANCEL, InstallAction.FORGET -> cancelled = true
                else -> throw IllegalArgumentException("Unknown InstallAction $action")
            }
            changed.signalAll()
        }

        private fun downloadAndExtract(checkExisting: Boolean): Pair<List<LaunchTargetSpec>, Long> {
            val partPath = if (isZipFile(record.filename)) PART_ARCHIVE else PART_BINARY
            val downloadedBytes = downloadToPart(partPath)
            checkpoint()

            return if (isZipFile(record.filename) || hasZipMagic(partPath)) {
                val extracted = extractZip(partPath, checkExisting)
                retryBroker { sink.delete(partPath, false) }
                val targets = ExePicker.pick(record.gameTitle, extracted.first)
                if (targets.isEmpty()) {
                    throw PluginException(pluginError(PluginError.CODE_CORRUPT, noExeMessage()))
                }
                targets to extracted.second
            } else {
                val safeName = sanitizeFilename(record.filename, fallback = "game.exe")
                retryBroker { sink.rename(partPath, safeName) }
                val targets = ExePicker.pick(record.gameTitle, listOf(ExeCandidate(safeName, downloadedBytes)))
                if (targets.isEmpty()) {
                    throw PluginException(pluginError(PluginError.CODE_CORRUPT, noExeMessage()))
                }
                targets to downloadedBytes
            }
        }

        /** Downloads the upload into [partPath] inside the host's broker, resuming via HTTP Range. */
        private fun downloadToPart(partPath: String): Long {
            val client = clientProvider()
            while (true) {
                checkpoint()
                val existing = retryBroker { sink.stat(partPath)?.sizeBytes ?: 0L }
                val downloadUrl = client.resolveDownloadUrl(record.uploadId, record.downloadKeyId)
                try {
                    client.openDownload(downloadUrl, rangeStart = existing).use { stream ->
                        val offset = if (stream.resumed) existing else 0L
                        val total = maxOf(stream.totalBytes, record.expectedBytes, offset)
                        setProgress(bytesDone = offset, bytesTotal = total)
                        if (stream.totalBytes > 0L && existing == stream.totalBytes && stream.resumed) {
                            return existing
                        }
                        val buf = ByteArray(COPY_BUFFER_BYTES)
                        var written = offset
                        streams.openWriteAt(sink, partPath, offset).use { out ->
                            while (true) {
                                checkpoint()
                                val n = stream.input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                written += n
                                setProgress(bytesDone = written, bytesTotal = maxOf(total, written))
                            }
                            out.flush()
                        }
                        return written
                    }
                } catch (_: DeadObjectException) {
                    awaitHost()
                }
            }
        }

        /** Streams every entry from [partPath] into [sink], skipping unchanged entries when verifying. */
        private fun extractZip(partPath: String, checkExisting: Boolean): Pair<List<ExeCandidate>, Long> {
            while (true) {
                checkpoint()
                try {
                    val exes = ArrayList<ExeCandidate>()
                    var totalInstalledBytes = 0L
                    var filesDone = 0
                    val buf = ByteArray(COPY_BUFFER_BYTES)
                    ZipInputStream(streams.openRead(sink, partPath)).use { zip ->
                        while (true) {
                            checkpoint()
                            val entry = zip.nextEntry ?: break
                            if (entry.isDirectory) continue
                            val cleanPath = sanitizeZipPath(entry.name) ?: continue
                            val declaredSize = entry.size
                            val existingStat = if (checkExisting && declaredSize >= 0L) {
                                sink.stat(cleanPath)
                            } else {
                                null
                            }
                            val entryBytes = if (existingStat != null && existingStat.sizeBytes == declaredSize) {
                                declaredSize
                            } else {
                                var written = 0L
                                streams.openWriteAt(sink, cleanPath, 0L).use { out ->
                                    while (true) {
                                        checkpoint()
                                        val n = zip.read(buf)
                                        if (n < 0) break
                                        out.write(buf, 0, n)
                                        written += n
                                    }
                                    out.flush()
                                }
                                written
                            }
                            totalInstalledBytes += entryBytes
                            filesDone++
                            if (cleanPath.endsWith(".exe", ignoreCase = true)) {
                                exes += ExeCandidate(cleanPath, entryBytes)
                            }
                            setProgress(filesDone = filesDone)
                        }
                    }
                    return exes to totalInstalledBytes
                } catch (_: DeadObjectException) {
                    awaitHost()
                }
            }
        }

        private fun hasZipMagic(relPath: String): Boolean = retryBroker {
            val header = ByteArray(4)
            val n = streams.openRead(sink, relPath).use { it.read(header) }
            n >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
        }

        /** Convergence fast-path: checks existing files in [sink] when `installedToken == buildToken`. */
        private fun findInstalledTargets(): Pair<List<LaunchTargetSpec>, Long>? {
            val exes = ArrayList<ExeCandidate>()
            var totalBytes = 0L
            fun walk(dir: String) {
                var token: String? = null
                do {
                    val page = retryBroker { sink.list(dir, token, 100) }
                    for (entry in page.entries.orEmpty()) {
                        val path = entry.relPath ?: continue
                        if (path.startsWith(".amphora-")) continue
                        if (entry.isDir) {
                            walk(path)
                        } else {
                            totalBytes += entry.sizeBytes.coerceAtLeast(0L)
                            if (path.endsWith(".exe", ignoreCase = true)) {
                                exes += ExeCandidate(path, entry.sizeBytes.coerceAtLeast(0L))
                            }
                        }
                    }
                    token = page.nextPageToken
                } while (token != null)
            }
            walk("")
            val targets = ExePicker.pick(record.gameTitle, exes)
            return if (targets.isNotEmpty()) targets to totalBytes else null
        }

        private fun <T> retryBroker(block: () -> T): T {
            while (true) {
                checkpoint()
                try {
                    return block()
                } catch (_: DeadObjectException) {
                    awaitHost()
                }
            }
        }

        private fun setProgress(bytesDone: Long? = null, bytesTotal: Long? = null, filesDone: Int? = null) =
            lock.withLock {
                if (bytesTotal != null) progress.bytesTotal = bytesTotal.coerceAtLeast(0L)
                if (bytesDone != null) {
                    progress.bytesDone = if (progress.bytesTotal > 0L) {
                        bytesDone.coerceIn(0L, progress.bytesTotal)
                    } else {
                        bytesDone.coerceAtLeast(0L)
                    }
                }
                if (filesDone != null) progress.filesDone = filesDone
                val seconds = (System.nanoTime() - startedAt) / 1e9
                progress.speedBps = if (seconds > 0.05) (progress.bytesDone / seconds).toLong() else 0L
                progress.etaSeconds = if (progress.speedBps > 0L && progress.bytesTotal > progress.bytesDone) {
                    ((progress.bytesTotal - progress.bytesDone) / progress.speedBps).toInt()
                } else {
                    -1
                }
                runCatching { cb.onProgress(snapshot()) }
                Unit
            }

        private fun checkpoint() = lock.withLock {
            if (paused && !cancelled) {
                val resumeTo = state.status
                report(state(InstallState.STATUS_PAUSED))
                while (paused && !cancelled) changed.await()
                if (!cancelled) report(state(resumeTo))
            }
            if (cancelled) throw CancellationException()
        }

        private fun awaitHost() = lock.withLock {
            val resumeTo = state.status
            hostGone = true
            report(state(InstallState.STATUS_WAITING_HOST), persist = true)
            while (hostGone && !cancelled) changed.await()
            if (cancelled) throw CancellationException()
            report(state(resumeTo))
        }

        private fun doneState(targets: List<LaunchTargetSpec>, installedSize: Long): InstallState =
            state(InstallState.STATUS_DONE).apply {
                result = InstallResult().apply {
                    installId = id
                    sourceGameId = record.sourceGameId
                    variantId = record.variantId
                    buildToken = record.buildToken
                    steamAppId = 0L
                    sizeBytes = installedSize
                    launchTargets = targets
                }
            }

        private fun report(newState: InstallState, persist: Boolean = false) = lock.withLock {
            state = newState
            record = record.copy(
                status = newState.status,
                bytesDone = progress.bytesDone,
                bytesTotal = progress.bytesTotal,
                filesDone = progress.filesDone,
                filesTotal = progress.filesTotal,
                resultSizeBytes = newState.result?.sizeBytes ?: record.resultSizeBytes,
                resultTargets = newState.result?.launchTargets?.map { t ->
                    StoredTarget(
                        exeRelPath = t.exeRelPath.orEmpty(),
                        workingDirRel = t.workingDirRel,
                        label = t.label.orEmpty(),
                        primary = t.primary,
                    )
                } ?: record.resultTargets,
                errorCode = newState.error?.code,
                errorUserMessage = newState.error?.userMessage,
                errorDebugMessage = newState.error?.debugMessage,
                errorRetryable = newState.error?.retryable ?: false,
            )
            if (persist || record.isTerminal) {
                store.upsert(record)
            }
            runCatching { cb.onState(newState) }
            Unit
        }

        private fun state(status: Int) = InstallState().apply {
            installId = id
            this.status = status
        }

        private fun snapshot() = InstallProgress().apply {
            installId = progress.installId
            bytesDone = progress.bytesDone
            bytesTotal = progress.bytesTotal
            filesDone = progress.filesDone
            filesTotal = progress.filesTotal
            speedBps = progress.speedBps
            etaSeconds = progress.etaSeconds
        }
    }

    companion object {
        internal const val PART_ARCHIVE = ".amphora-archive.zip.part"
        internal const val PART_BINARY = ".amphora-download.part"
        private const val COPY_BUFFER_BYTES = 32 * 1024

        private fun isZipFile(name: String): Boolean = name.endsWith(".zip", ignoreCase = true)

        internal fun sanitizeZipPath(raw: String): String? {
            val normalized = raw.replace('\\', '/').trimStart('/')
            val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
            if (segments.isEmpty() || segments.any { it == ".." || it.contains('\u0000') }) return null
            return segments.joinToString("/")
        }

        internal fun sanitizeFilename(raw: String, fallback: String): String {
            val clean = raw.replace('\\', '/').substringAfterLast('/').trim()
            if (clean.isEmpty() || clean == "." || clean == ".." || clean.contains('\u0000')) return fallback
            return clean
        }
    }
}
