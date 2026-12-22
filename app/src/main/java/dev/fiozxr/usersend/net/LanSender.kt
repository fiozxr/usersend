package dev.fiozxr.usersend.net

import dev.fiozxr.usersend.server.SharedItem
import dev.fiozxr.usersend.server.TransferStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

sealed class LanSendResult {
    data class Sent(val count: Int, val totalBytes: Long) : LanSendResult()
    data class Declined(val by: String) : LanSendResult()
    data class TimedOut(val who: String) : LanSendResult()
    data class Failed(val message: String) : LanSendResult()
    data object Cancelled : LanSendResult()
}

/**
 * Client side of the app-to-app transfer protocol:
 *  1. POST /api/lan/prepare-upload (waits while the receiver accepts/declines)
 *  2. POST /api/lan/upload for every file with its single-use token
 *  3. POST /api/lan/cancel on failure/cancellation (best effort)
 */
object LanSender {

    private class Prepared(
        val id: String,
        val item: SharedItem,
        val temp: File?,
        val size: Long,
    )

    private class SendCancelled : IOException("cancelled")

    fun send(
        target: LanTarget,
        items: List<SharedItem>,
        store: TransferStore,
        me: LanIdentity,
        onProgress: (sentBytes: Long, totalBytes: Long, filesDone: Int, filesTotal: Int) -> Unit = { _, _, _, _ -> },
        onFileProgress: (index: Int, name: String, sentInFile: Long, fileSize: Long) -> Unit = { _, _, _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): LanSendResult {
        if (items.isEmpty()) return LanSendResult.Failed("Nothing selected")
        val prepared = ArrayList<Prepared>()
        try {
            items.forEachIndexed { index, item ->
                if (item.size >= 0) {
                    prepared += Prepared("f${index + 1}", item, null, item.size)
                } else {
                    val tmp = store.spoolForSending(item)
                        ?: return LanSendResult.Failed("Cannot read ${item.name}")
                    prepared += Prepared("f${index + 1}", item, tmp, tmp.length())
                }
            }
            val totalBytes = prepared.sumOf { it.size }
            val totalItems = prepared.size

            val info = JSONObject()
                .put("alias", me.alias)
                .put("deviceModel", me.deviceModel)
                .put("fingerprint", me.fingerprint)
                .put("version", me.version)
                .put("port", me.port)
                .put("protocol", LAN_PROTOCOL)
            val files = JSONArray()
            prepared.forEach { p ->
                files.put(
                    JSONObject()
                        .put("id", p.id)
                        .put("fileName", p.item.name)
                        .put("size", p.size)
                        .put("mime", p.item.mime.ifBlank { "application/octet-stream" }),
                )
            }
            val body = JSONObject().put("info", info).put("files", files)
                .toString().toByteArray(Charsets.UTF_8)

            // ---- 1. prepare-upload (may wait up to 120 s for the receiver to accept)
            val prepConn = openJsonPost("${target.baseUrl}/api/lan/prepare-upload", me.version)
            prepConn.readTimeout = 130_000
            var prepCode: Int
            var prepText: String
            try {
                // Buffered (non-streaming) mode keeps the JSON error body (403 declined,
                // 408 timeout, 404 old version) readable on every JDK/Android runtime.
                prepConn.outputStream.use { it.write(body) }
                prepCode = prepConn.responseCode
                prepText = readResponse(prepConn, prepCode)
            } catch (e: IOException) {
                prepConn.disconnect()
                return LanSendResult.Failed(e.message ?: "Connection failed")
            }
            prepConn.disconnect()

            if (prepCode == 403) {
                val obj = parseJson(prepText)
                if (obj?.optBoolean("declined") == true) return LanSendResult.Declined(target.alias)
                return LanSendResult.Failed(obj?.optString("error").orEmpty().ifBlank { "Transfer refused" })
            }
            if (prepCode == 408) {
                return LanSendResult.TimedOut(target.alias)
            }
            if (prepCode != 200) {
                val obj = parseJson(prepText)
                val msg = obj?.optString("error").orEmpty()
                if (prepCode == 404) {
                    return LanSendResult.Failed("This device is not running a compatible UserSend version. Try the web panel instead.")
                }
                return LanSendResult.Failed(msg.ifBlank { "Receiver refused the transfer (HTTP $prepCode)" })
            }
            val prep = parseJson(prepText) ?: return LanSendResult.Failed("Invalid response from receiver")
            val sessionId = prep.optString("sessionId")
            val tokens = prep.optJSONObject("tokens")
            if (sessionId.isBlank() || tokens == null) {
                return LanSendResult.Failed("Receiver did not start a transfer session")
            }

            // ---- 2. upload each file with its own token
            var sent = 0L
            var doneFiles = 0
            prepared.forEachIndexed { index, p ->
                if (isCancelled()) {
                    cancelSession(target, sessionId, me.version)
                    return LanSendResult.Cancelled
                }
                onFileProgress(index, p.item.name, 0L, p.size)
                val token = tokens.optString(p.id)
                if (token.isBlank()) {
                    cancelSession(target, sessionId, me.version)
                    return LanSendResult.Failed("Receiver did not return an upload token")
                }
                val uploadConn = URL("${target.baseUrl}/api/lan/upload").openConnection() as HttpURLConnection
                uploadConn.requestMethod = "POST"
                uploadConn.doOutput = true
                uploadConn.connectTimeout = 8_000
                uploadConn.readTimeout = 60_000
                uploadConn.instanceFollowRedirects = false
                uploadConn.setRequestProperty("Content-Type", p.item.mime.ifBlank { "application/octet-stream" })
                uploadConn.setRequestProperty("X-UserSend-Transfer", sessionId)
                uploadConn.setRequestProperty("X-UserSend-File", p.id)
                uploadConn.setRequestProperty("X-UserSend-Token", token)
                uploadConn.setRequestProperty("User-Agent", "UserSend-Android/${me.version}")

                val input = p.temp?.inputStream() ?: store.openInputStream(p.item)
                if (input == null) {
                    uploadConn.disconnect()
                    cancelSession(target, sessionId, me.version)
                    return LanSendResult.Failed("Cannot read ${p.item.name}")
                }
                var uploadCode: Int
                var uploadText: String
                try {
                    uploadConn.setFixedLengthStreamingMode(p.size)
                    input.use { ins ->
                        uploadConn.outputStream.use { out ->
                            val buf = ByteArray(64 * 1024)
                            var fileWritten = 0L
                            while (fileWritten < p.size) {
                                if (isCancelled()) throw SendCancelled()
                                val want = minOf(buf.size.toLong(), p.size - fileWritten).toInt()
                                val n = ins.read(buf, 0, want)
                                if (n < 0) break
                                if (n == 0) continue
                                out.write(buf, 0, n)
                                fileWritten += n
                                sent += n
                                onFileProgress(index, p.item.name, fileWritten, p.size)
                                onProgress(sent, totalBytes, doneFiles, totalItems)
                            }
                            if (fileWritten != p.size) {
                                throw IOException("${p.item.name} changed while sending")
                            }
                        }
                    }
                    uploadCode = uploadConn.responseCode
                    uploadText = readResponse(uploadConn, uploadCode)
                } catch (e: SendCancelled) {
                    uploadConn.disconnect()
                    cancelSession(target, sessionId, me.version)
                    return LanSendResult.Cancelled
                } catch (e: IOException) {
                    uploadConn.disconnect()
                    cancelSession(target, sessionId, me.version)
                    return LanSendResult.Failed(e.message ?: "Upload failed")
                }
                uploadConn.disconnect()
                if (uploadCode != 200) {
                    cancelSession(target, sessionId, me.version)
                    val msg = parseJson(uploadText)?.optString("error").orEmpty()
                    return LanSendResult.Failed(msg.ifBlank { "Upload failed (HTTP $uploadCode)" })
                }
                doneFiles++
                onProgress(sent, totalBytes, doneFiles, totalItems)
            }
            return LanSendResult.Sent(prepared.size, totalBytes)
        } finally {
            prepared.forEach { it.temp?.delete() }
        }
    }

    private fun openJsonPost(url: String, version: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 8_000
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "UserSend-Android/$version")
        }

    private fun cancelSession(target: LanTarget, sessionId: String, version: String) {
        runCatching {
            val conn = (URL("${target.baseUrl}/api/lan/cancel").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 2_000
                readTimeout = 2_000
                instanceFollowRedirects = false
                setRequestProperty("X-UserSend-Transfer", sessionId)
                setRequestProperty("User-Agent", "UserSend-Android/$version")
                setFixedLengthStreamingMode(0)
            }
            conn.outputStream.use { }
            conn.responseCode
            conn.disconnect()
        }
    }

    private fun readResponse(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        return stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
    }

    private fun parseJson(text: String): JSONObject? =
        runCatching { JSONObject(text) }.getOrNull()
}
