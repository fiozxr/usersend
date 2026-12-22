package dev.fiozxr.usersend.server

import dev.fiozxr.usersend.net.LanPeerInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A file announced in a prepare-upload request. */
data class LanFileMeta(
    val id: String,
    val fileName: String,
    val size: Long,
    val mime: String,
)

/** An app-to-app transfer waiting for the user to accept or decline it. */
data class IncomingRequest(
    val id: String,
    val sender: LanPeerInfo,
    val files: List<LanFileMeta>,
    val receivedAt: Long,
) {
    val totalSize: Long get() = files.sumOf { it.size.coerceAtLeast(0L) }
}

/** Result of an upload token check. */
data class AuthorizedUpload(
    val meta: LanFileMeta,
    val sender: LanPeerInfo,
    val fileCount: Int,
)

/**
 * Live progress of an accepted app-to-app receive. Published through
 * [IncomingTransfers.activeReceives] so the Receive tab can show a progress
 * card without polling the server.
 */
data class ReceiveProgress(
    val sessionId: String,
    val sender: LanPeerInfo,
    val filesTotal: Int,
    val filesDone: Int,
    val bytesTotal: Long,
    val bytesReceived: Long,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val failed: Boolean = false,
    val currentFile: String = "",
    val saved: List<String> = emptyList(),
) {
    val done: Boolean get() = finishedAt != null
    val fraction: Float
        get() = if (bytesTotal <= 0) 0f else (bytesReceived.toFloat() / bytesTotal).coerceIn(0f, 1f)
}

sealed class LanApproval {
    data object Accepted : LanApproval()
    data object Declined : LanApproval()
    data object TimedOut : LanApproval()
}

/**
 * Coordinates app-to-app transfers like LocalSend: the sender's prepare-upload
 * request either waits for the receiver to tap Accept/Decline in the app
 * (exposed through [pendingRequests]) or is auto-accepted by policy. Once
 * accepted, each announced file gets a single-use upload token.
 */
class IncomingTransfers(
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    private class Pending(val request: IncomingRequest, val latch: CountDownLatch) {
        @Volatile var accepted: Boolean = false
    }

    private class UploadSession(
        val request: IncomingRequest,
        val tokens: MutableMap<String, String>,
        val expiresAt: Long,
    )

    private class ProgressEntry(val request: IncomingRequest, val startedAt: Long) {
        var bytesReceived = 0L
        var filesDone = 0
        var finishedAt: Long? = null
        var failed = false
        var currentFile = ""
        val saved = ArrayList<String>()
    }

    private val lock = Any()
    private val pending = LinkedHashMap<String, Pending>()
    private val sessions = HashMap<String, UploadSession>()
    private val progress = LinkedHashMap<String, ProgressEntry>()

    // Senders the user already accepted in this run: their next transfer is
    // accepted without another prompt. Keyed by the announced fingerprint (or
    // address when a very old sender has none); never persisted.
    private val trusted = HashSet<String>()

    private val _pendingRequests = MutableStateFlow<List<IncomingRequest>>(emptyList())
    val pendingRequests: StateFlow<List<IncomingRequest>> = _pendingRequests.asStateFlow()

    private val _activeReceives = MutableStateFlow<List<ReceiveProgress>>(emptyList())
    val activeReceives: StateFlow<List<ReceiveProgress>> = _activeReceives.asStateFlow()

    /**
     * Blocks until [accept]/[decline] is called for [request.id] or [timeoutMs]
     * elapses. Used by the HTTP handler so the sender's request stays open
     * while the receiver decides.
     */
    fun requestApproval(
        request: IncomingRequest,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): LanApproval {
        val p = Pending(request, CountDownLatch(1))
        synchronized(lock) {
            pending[request.id] = p
            publishLocked()
        }
        val done = try {
            p.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        synchronized(lock) {
            pending.remove(request.id)
            publishLocked()
        }
        return when {
            !done -> LanApproval.TimedOut
            p.accepted -> LanApproval.Accepted
            else -> LanApproval.Declined
        }
    }

    fun accept(requestId: String): Boolean = respond(requestId, true)

    fun decline(requestId: String): Boolean = respond(requestId, false)

    private fun respond(requestId: String, accepted: Boolean): Boolean {
        val p = synchronized(lock) {
            val found = pending[requestId] ?: return false
            if (accepted) trusted += trustKey(found.request.sender)
            found
        }
        p.accepted = accepted
        p.latch.countDown()
        return true
    }

    private fun trustKey(sender: LanPeerInfo): String =
        sender.fingerprint.takeIf { it.isNotBlank() }?.let { "fp:$it" }
            ?: "addr:${sender.ip}:${sender.port}"

    /** True when the user already accepted this sender in this run. */
    fun isTrusted(sender: LanPeerInfo): Boolean = synchronized(lock) { trustKey(sender) in trusted }

    /** Remembers a sender after a successful transfer so the next one skips the prompt. */
    fun trust(sender: LanPeerInfo) {
        if (sender.fingerprint.isBlank() && sender.ip.isBlank()) return
        synchronized(lock) { trusted += trustKey(sender) }
    }

    /** Forgets every remembered sender (tests / a future "trusted devices" UI). */
    fun clearTrusted(): Int = synchronized(lock) {
        val count = trusted.size
        trusted.clear()
        count
    }

    /** Creates the upload session + per-file tokens after the transfer was accepted. */
    fun openSession(request: IncomingRequest): Pair<String, Map<String, String>> {
        val sessionId = hex(8)
        val tokens = request.files.associate { it.id to hex(16) }
        synchronized(lock) {
            cleanupLocked()
            sessions[sessionId] = UploadSession(
                request = request,
                tokens = tokens.toMutableMap(),
                expiresAt = clock() + SESSION_TTL_MS,
            )
            progress[sessionId] = ProgressEntry(request, clock())
            publishProgressLocked()
        }
        return sessionId to tokens
    }

    /** Counts streamed bytes for the Receive tab progress card (throttled by the caller). */
    fun recordBytes(sessionId: String, fileId: String, count: Long) {
        if (count <= 0) return
        synchronized(lock) {
            val entry = progress[sessionId] ?: return
            if (entry.finishedAt != null) return
            entry.bytesReceived += count
            entry.currentFile =
                entry.request.files.firstOrNull { it.id == fileId }?.fileName.orEmpty()
            publishProgressLocked()
        }
    }

    /** Marks one announced file as saved; finishes the card when all files arrived. */
    fun markFileSaved(sessionId: String, savedName: String) {
        synchronized(lock) {
            val entry = progress[sessionId] ?: return
            if (entry.finishedAt != null) return
            entry.filesDone += 1
            entry.saved += savedName
            entry.currentFile = ""
            if (entry.filesDone >= entry.request.files.size) entry.finishedAt = clock()
            publishProgressLocked()
        }
    }

    /** Marks a receive as failed/cancelled (upload error, size mismatch, sender cancel). */
    fun failProgress(sessionId: String) {
        synchronized(lock) {
            val entry = progress[sessionId] ?: return
            if (entry.finishedAt != null) return
            entry.failed = true
            entry.finishedAt = clock()
            entry.currentFile = ""
            publishProgressLocked()
        }
    }

    /** Removes a finished receive card (the user tapped dismiss). */
    fun dismissProgress(sessionId: String) {
        synchronized(lock) {
            progress.remove(sessionId)
            publishProgressLocked()
        }
    }

    /**
     * Validates and consumes the single-use token for [fileId]. Returns null
     * when the session is unknown/expired, the file was already uploaded, or
     * the token is wrong.
     */
    fun authorizeUpload(sessionId: String, fileId: String, token: String): AuthorizedUpload? {
        synchronized(lock) {
            cleanupLocked()
            val s = sessions[sessionId] ?: return null
            val expected = s.tokens[fileId] ?: return null
            if (!MessageDigest.isEqual(
                    expected.toByteArray(Charsets.UTF_8),
                    token.toByteArray(Charsets.UTF_8),
                )
            ) return null
            val meta = s.request.files.firstOrNull { it.id == fileId } ?: return null
            s.tokens.remove(fileId)
            if (s.tokens.isEmpty()) sessions.remove(sessionId)
            return AuthorizedUpload(meta, s.request.sender, s.request.files.size)
        }
    }

    fun cancel(sessionId: String) {
        synchronized(lock) {
            sessions.remove(sessionId)
            progress[sessionId]?.let { entry ->
                if (entry.finishedAt == null) {
                    entry.failed = true
                    entry.finishedAt = clock()
                }
            }
            publishProgressLocked()
        }
    }

    private fun cleanupLocked() {
        val now = clock()
        sessions.entries.removeAll { it.value.expiresAt <= now }
        // Stalled receives (sender vanished) finish as failed after the session TTL;
        // finished cards linger briefly so the user can see the result.
        progress.entries.removeAll { (_, entry) ->
            val finished = entry.finishedAt
            if (finished != null) {
                now - finished > PROGRESS_LINGER_MS
            } else if (now - entry.startedAt > SESSION_TTL_MS) {
                entry.failed = true
                entry.finishedAt = now
                false
            } else {
                false
            }
        }
    }

    private fun publishLocked() {
        _pendingRequests.value = pending.values.map { it.request }
    }

    private fun publishProgressLocked() {
        cleanupLocked()
        _activeReceives.value = progress.map { (sessionId, e) ->
            ReceiveProgress(
                sessionId = sessionId,
                sender = e.request.sender,
                filesTotal = e.request.files.size,
                filesDone = e.filesDone,
                bytesTotal = e.request.totalSize,
                bytesReceived = e.bytesReceived,
                startedAt = e.startedAt,
                finishedAt = e.finishedAt,
                failed = e.failed,
                currentFile = e.currentFile,
                saved = e.saved.toList(),
            )
        }
    }

    private fun hex(bytes: Int): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 120_000L
        const val SESSION_TTL_MS = 10 * 60_000L

        /** How long a finished receive card stays visible on the Receive tab. */
        const val PROGRESS_LINGER_MS = 60_000L
    }
}
