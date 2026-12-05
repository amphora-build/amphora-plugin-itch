package build.amphora.plugin.itch

import build.amphora.plugin.InstallResult
import build.amphora.plugin.InstallState
import build.amphora.plugin.LaunchTargetSpec
import build.amphora.plugin.PluginError
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Persisted state of one install task so `attachInstall` survives both host death and plugin
 * process death (`am kill`): terminal states replay immediately, and interrupted installs resume
 * from their `.part` file inside the host's `FileBroker`.
 */
internal data class StoredInstall(
    val callerUid: Int,
    val installId: String,
    val sourceGameId: String,
    val variantId: String,
    val gameTitle: String,
    val downloadKeyId: Long?,
    val uploadId: Long,
    val filename: String,
    val buildToken: String,
    val expectedBytes: Long,
    val verify: Boolean,
    val status: Int,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val resultTargets: List<StoredTarget> = emptyList(),
    val resultSizeBytes: Long = 0L,
    val errorCode: Int? = null,
    val errorUserMessage: String? = null,
    val errorDebugMessage: String? = null,
    val errorRetryable: Boolean = false,
) {
    val isTerminal: Boolean
        get() = status == InstallState.STATUS_DONE ||
            status == InstallState.STATUS_FAILED ||
            status == InstallState.STATUS_CANCELLED

    fun toInstallState(): InstallState = InstallState().apply {
        installId = this@StoredInstall.installId
        status = this@StoredInstall.status
        if (status == InstallState.STATUS_DONE) {
            result = InstallResult().apply {
                installId = this@StoredInstall.installId
                sourceGameId = this@StoredInstall.sourceGameId
                variantId = this@StoredInstall.variantId
                buildToken = this@StoredInstall.buildToken
                steamAppId = 0L
                sizeBytes = this@StoredInstall.resultSizeBytes
                launchTargets = resultTargets.map { t ->
                    LaunchTargetSpec().apply {
                        exeRelPath = t.exeRelPath
                        workingDirRel = t.workingDirRel
                        args = emptyArray()
                        label = t.label
                        primary = t.primary
                    }
                }
            }
        }
        if (status == InstallState.STATUS_FAILED && errorCode != null) {
            error = PluginError().apply {
                code = errorCode
                userMessage = errorUserMessage.orEmpty()
                debugMessage = errorDebugMessage
                retryable = errorRetryable
            }
        }
    }
}

internal data class StoredTarget(
    val exeRelPath: String,
    val workingDirRel: String?,
    val label: String,
    val primary: Boolean,
)

/** Atomic JSON store for [StoredInstall] records in the plugin's private files directory. */
internal class InstallStore(private val file: File) {
    private val lock = Any()

    fun readAll(): List<StoredInstall> = synchronized(lock) {
        if (!file.isFile) return emptyList()
        val text = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return emptyList()
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        val out = ArrayList<StoredInstall>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::decode)?.let { out += it }
        }
        out
    }

    fun upsert(record: StoredInstall) = synchronized(lock) {
        val all = readAll().filterNot { it.callerUid == record.callerUid && it.installId == record.installId } + record
        writeAll(all)
    }

    fun remove(callerUid: Int, installId: String) = synchronized(lock) {
        val all = readAll().filterNot { it.callerUid == callerUid && it.installId == installId }
        writeAll(all)
    }

    private fun writeAll(records: List<StoredInstall>) {
        file.parentFile?.mkdirs()
        val arr = JSONArray()
        records.forEach { arr.put(encode(it)) }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(arr.toString(), StandardCharsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString(), StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    private fun encode(r: StoredInstall): JSONObject = JSONObject().apply {
        put("callerUid", r.callerUid)
        put("installId", r.installId)
        put("sourceGameId", r.sourceGameId)
        put("variantId", r.variantId)
        put("gameTitle", r.gameTitle)
        if (r.downloadKeyId != null) put("downloadKeyId", r.downloadKeyId)
        put("uploadId", r.uploadId)
        put("filename", r.filename)
        put("buildToken", r.buildToken)
        put("expectedBytes", r.expectedBytes)
        put("verify", r.verify)
        put("status", r.status)
        put("bytesDone", r.bytesDone)
        put("bytesTotal", r.bytesTotal)
        put("filesDone", r.filesDone)
        put("filesTotal", r.filesTotal)
        put("resultSizeBytes", r.resultSizeBytes)
        val targets = JSONArray()
        r.resultTargets.forEach { t ->
            targets.put(
                JSONObject().apply {
                    put("exeRelPath", t.exeRelPath)
                    if (t.workingDirRel != null) put("workingDirRel", t.workingDirRel)
                    put("label", t.label)
                    put("primary", t.primary)
                },
            )
        }
        put("resultTargets", targets)
        if (r.errorCode != null) {
            put("errorCode", r.errorCode)
            put("errorUserMessage", r.errorUserMessage.orEmpty())
            if (r.errorDebugMessage != null) put("errorDebugMessage", r.errorDebugMessage)
            put("errorRetryable", r.errorRetryable)
        }
    }

    private fun decode(o: JSONObject): StoredInstall? {
        val installId = o.optString("installId", "")
        if (installId.isEmpty()) return null
        val targetsArr = o.optJSONArray("resultTargets")
        val targets = ArrayList<StoredTarget>()
        if (targetsArr != null) {
            for (i in 0 until targetsArr.length()) {
                val t = targetsArr.optJSONObject(i) ?: continue
                targets += StoredTarget(
                    exeRelPath = t.optString("exeRelPath", ""),
                    workingDirRel = t.optString("workingDirRel", "").ifEmpty { null },
                    label = t.optString("label", ""),
                    primary = t.optBoolean("primary", false),
                )
            }
        }
        return StoredInstall(
            callerUid = o.optInt("callerUid", -1),
            installId = installId,
            sourceGameId = o.optString("sourceGameId", ""),
            variantId = o.optString("variantId", ""),
            gameTitle = o.optString("gameTitle", ""),
            downloadKeyId = if (o.has("downloadKeyId")) o.optLong("downloadKeyId") else null,
            uploadId = o.optLong("uploadId", 0L),
            filename = o.optString("filename", ""),
            buildToken = o.optString("buildToken", ""),
            expectedBytes = o.optLong("expectedBytes", 0L),
            verify = o.optBoolean("verify", false),
            status = o.optInt("status", InstallState.STATUS_QUEUED),
            bytesDone = o.optLong("bytesDone", 0L),
            bytesTotal = o.optLong("bytesTotal", 0L),
            filesDone = o.optInt("filesDone", 0),
            filesTotal = o.optInt("filesTotal", 0),
            resultTargets = targets,
            resultSizeBytes = o.optLong("resultSizeBytes", 0L),
            errorCode = if (o.has("errorCode")) o.optInt("errorCode") else null,
            errorUserMessage = o.optString("errorUserMessage", "").ifEmpty { null },
            errorDebugMessage = o.optString("errorDebugMessage", "").ifEmpty { null },
            errorRetryable = o.optBoolean("errorRetryable", false),
        )
    }

    companion object {
        fun tryRead(file: File): List<StoredInstall> = try {
            InstallStore(file).readAll()
        } catch (_: IOException) {
            emptyList()
        }
    }
}
