package dev.fiozxr.usersend.server

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * Code-pairing authentication (replaces the old per-install token).
 *
 * The sender's phone displays four 3-digit numbers with one of them highlighted —
 * the answer. A browser that opens the server's address gets the same four numbers
 * (shuffled per challenge) and must tap the one highlighted on the sender's phone.
 * Picking the right one creates a session; its opaque token travels back as an
 * HttpOnly cookie and in the JSON body (for non-browser clients).
 *
 * Security properties:
 *  - The challenge is global and rotates after every wrong pick and every success,
 *    so a code that was seen or guessed never works twice.
 *  - After 3 wrong picks in a row a client IP is blocked automatically; only
 *    the phone owner can unblock it from Settings → Receive → Blocked devices.
 *  - Sessions are random 128-bit tokens; the public session id is separate
 *    from the secret token.
 *
 * Everything here is in memory: stopping sharing ends all sessions and resets
 * the code, which is exactly what a LAN-only beta needs.
 */
class PairingAuth(
    private val random: SecureRandom = SecureRandom(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Challenge(
        val id: String,
        val options: List<String>,
        val answerIndex: Int,
    ) {
        val answer: String get() = options[answerIndex]
    }

    class Session internal constructor(
        val id: String,
        val token: String,
        val label: String,
        val ip: String,
        val connectedAt: Long,
    ) {
        @Volatile var lastSeenAt: Long = connectedAt
        @Volatile var requests: Int = 0
        /** Favourite devices may upload even when general Quick Save is off. */
        @Volatile var favourite: Boolean = false
    }

    data class Activity(
        val id: Long,
        val at: Long,
        val kind: String,
        val text: String,
    )

    /** A client IP blocked after too many wrong pairing picks (unblocked in Settings). */
    data class BlockedClient(
        val ip: String,
        val label: String,
        val blockedAt: Long,
    )

    data class Snapshot(
        val challenge: Challenge,
        val sessions: List<Session>,
        val activity: List<Activity>,
        val blocked: List<BlockedClient> = emptyList(),
    )

    sealed class PairResult {
        data class Success(val session: Session) : PairResult()
        data class Wrong(val attemptsLeft: Int, val newChallenge: Challenge) : PairResult()
        data class Stale(val newChallenge: Challenge) : PairResult()
        data class Blocked(val newChallenge: Challenge) : PairResult()
        data class Invalid(val message: String) : PairResult()
    }

    private class Attempts(
        var failures: Int = 0,
        var label: String = "Unknown device",
        var blockedAt: Long = 0,
    )

    private val lock = Any()
    private val attempts = HashMap<String, Attempts>()
    private var nextActivityId = 1L

    private val _state = MutableStateFlow(
        Snapshot(challenge = newChallenge(), sessions = emptyList(), activity = emptyList()),
    )
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    val currentChallenge: Challenge
        get() = _state.value.challenge

    // ------------------------------------------------------------- pairing

    fun pair(ip: String, userAgent: String?, challengeId: String?, choice: String): PairResult {
        val clean = choice.trim()
        if (!THREE_DIGITS.matches(clean)) return PairResult.Invalid("Pick the number shown on the sender's phone")
        val now = clock()
        synchronized(lock) {
            val att = attempts[ip]
            if (att != null && att.blockedAt > 0) {
                // Blocked after MAX_FAILURES wrong picks — only the phone owner can unblock.
                return PairResult.Blocked(_state.value.challenge)
            }
            val current = _state.value.challenge
            if (challengeId != null && challengeId != current.id) {
                // The screen moved on (someone else paired or guessed); not this client's fault.
                return PairResult.Stale(current)
            }
            if (clean == current.answer) {
                attempts.remove(ip)
                val session = createSessionLocked(ip, userAgent, now)
                rotateLocked()
                publishBlockedLocked()
                return PairResult.Success(session)
            }

            val a = att ?: Attempts().also { attempts[ip] = it }
            a.failures++
            a.label = deviceLabel(userAgent)
            rotateLocked()
            if (a.failures >= MAX_FAILURES) {
                a.blockedAt = now
                logLocked("failed", "${a.label} ($ip) blocked after $MAX_FAILURES wrong numbers — unblock in UserSend settings", now)
                publishBlockedLocked()
                return PairResult.Blocked(_state.value.challenge)
            }
            logLocked("failed", "${a.label} ($ip) picked a wrong number", now)
            return PairResult.Wrong(MAX_FAILURES - a.failures, _state.value.challenge)
        }
    }

    /** True while [ip] is blocked after too many wrong pairing picks. */
    fun isBlocked(ip: String): Boolean = synchronized(lock) {
        (attempts[ip]?.blockedAt ?: 0) > 0
    }

    /** Removes the block on [ip] (Settings → Receive → Blocked devices). */
    fun unblock(ip: String): Boolean {
        synchronized(lock) {
            val att = attempts[ip] ?: return false
            if (att.blockedAt <= 0) return false
            attempts.remove(ip)
            publishBlockedLocked()
            logLocked("unblock", "unblocked ${att.label} ($ip)", clock())
            return true
        }
    }

    /** Unblocks every blocked client; returns how many were removed. */
    fun unblockAll(): Int {
        synchronized(lock) {
            val blocked = attempts.filterValues { it.blockedAt > 0 }
            if (blocked.isEmpty()) return 0
            blocked.keys.forEach { attempts.remove(it) }
            publishBlockedLocked()
            logLocked("unblock", "unblocked ${blocked.size} device(s)", clock())
            return blocked.size
        }
    }

    private fun publishBlockedLocked() {
        val list = attempts.entries
            .filter { it.value.blockedAt > 0 }
            .map { BlockedClient(it.key, it.value.label, it.value.blockedAt) }
            .sortedBy { it.blockedAt }
        _state.value = _state.value.copy(blocked = list)
    }

    // ------------------------------------------------------------ sessions

    /** Resolves a session token and refreshes its activity timestamp. */
    fun authenticate(token: String?): Session? {
        if (token.isNullOrBlank()) return null
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        val session = _state.value.sessions.firstOrNull {
            MessageDigest.isEqual(it.token.toByteArray(Charsets.UTF_8), tokenBytes)
        } ?: return null
        session.lastSeenAt = clock()
        session.requests += 1
        return session
    }

    fun sessions(): List<Session> = _state.value.sessions

    /**
     * Session used when "Require PIN" is off and pairing is disabled. It is
     * not stored in the session list (so it cannot be revoked or counted).
     */
    fun openSession(ip: String, userAgent: String?): Session = Session(
        id = OPEN_SESSION_ID,
        token = "",
        label = deviceLabel(userAgent),
        ip = ip.ifBlank { "unknown" },
        connectedAt = System.currentTimeMillis(),
    )

    /** Marks a real session as favourite and notifies observers. */
    fun setFavourite(id: String, favourite: Boolean): Boolean {
        synchronized(lock) {
            val target = _state.value.sessions.firstOrNull { it.id == id } ?: return false
            target.favourite = favourite
            _state.value = _state.value.copy()
            return true
        }
    }

    /** Disconnects a session by its public id. Returns true if it existed. */
    fun revoke(id: String, by: Session? = null): Boolean {
        synchronized(lock) {
            val target = _state.value.sessions.firstOrNull { it.id == id } ?: return false
            _state.value = _state.value.copy(sessions = _state.value.sessions.filterNot { it.id == id })
            val now = clock()
            if (by != null && by.id != target.id) {
                logLocked("revoke", "${target.label} (${target.ip}) removed by ${by.label} (${by.ip})", now)
            } else {
                logLocked("revoke", "${target.label} (${target.ip}) was disconnected", now)
            }
            return true
        }
    }

    /** The session's own device unpairs itself. Returns true if it existed. */
    fun logout(session: Session): Boolean {
        synchronized(lock) {
            if (_state.value.sessions.none { it.id == session.id }) return false
            _state.value = _state.value.copy(sessions = _state.value.sessions.filterNot { it.id == session.id })
            logLocked("disconnect", "${session.label} (${session.ip}) disconnected", clock())
            return true
        }
    }

    // ------------------------------------------------------------ activity

    /** Appends an activity-feed entry attributed to [actor]. */
    fun log(kind: String, actor: Session?, what: String) {
        synchronized(lock) {
            val who = if (actor != null) "${actor.label} (${actor.ip}) " else ""
            logLocked(kind, who + what, clock())
        }
    }

    private fun logLocked(kind: String, text: String, now: Long) {
        val entry = Activity(nextActivityId++, now, kind, text)
        val updated = (listOf(entry) + _state.value.activity).take(ACTIVITY_LIMIT)
        _state.value = _state.value.copy(activity = updated)
    }

    // ------------------------------------------------------------ internals

    private fun createSessionLocked(ip: String, userAgent: String?, now: Long): Session {
        val existing = _state.value.sessions
        var id: String
        do {
            id = hex(4)
        } while (existing.any { it.id == id })
        val label = deviceLabel(userAgent)
        val session = Session(
            id = id,
            token = hex(16),
            label = label,
            ip = ip.ifBlank { "unknown" },
            connectedAt = now,
        )
        var sessions = existing + session
        if (sessions.size > MAX_SESSIONS) {
            // Drop the oldest sessions so a pairing spree cannot grow memory unbounded.
            sessions = sessions.sortedBy { it.connectedAt }.takeLast(MAX_SESSIONS)
        }
        _state.value = _state.value.copy(sessions = sessions)
        logLocked("pair", "$label (${session.ip}) paired", now)
        return session
    }

    private fun rotateLocked(): Challenge {
        val fresh = newChallenge()
        _state.value = _state.value.copy(challenge = fresh)
        return fresh
    }

    private fun newChallenge(): Challenge {
        val pool = LinkedHashSet<Int>()
        while (pool.size < 4) pool.add(100 + random.nextInt(900))
        val numbers = pool.toMutableList()
        for (i in numbers.lastIndex downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = numbers[i]
            numbers[i] = numbers[j]
            numbers[j] = tmp
        }
        val id = hex(4)
        return Challenge(
            id = id,
            options = numbers.map { it.toString() },
            answerIndex = random.nextInt(4),
        )
    }

    private fun hex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return bytes.joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    companion object {
        const val MAX_FAILURES = 3
        const val MAX_SESSIONS = 32
        const val ACTIVITY_LIMIT = 100
        const val OPEN_SESSION_ID = "open"

        private val THREE_DIGITS = Regex("\\d{3}")

        /** Friendly device name from a User-Agent header, e.g. "Chrome on Android". */
        fun deviceLabel(userAgent: String?): String {
            val ua = userAgent?.trim().orEmpty()
            if (ua.isEmpty()) return "Unknown device"
            val browser = when {
                ua.contains("Edg/", true) || ua.contains("EdgA/", true) || ua.contains("EdgiOS/", true) -> "Edge"
                ua.contains("OPR/", true) || ua.contains("Opera", true) -> "Opera"
                ua.contains("Firefox/", true) || ua.contains("FxiOS/", true) -> "Firefox"
                ua.contains("Chrome/", true) || ua.contains("CriOS/", true) -> "Chrome"
                ua.contains("Safari/", true) -> "Safari"
                ua.startsWith("curl/", true) -> "curl"
                ua.contains("okhttp", true) -> "okhttp"
                ua.contains("Dalvik", true) -> "Android app"
                else -> ua.substringBefore('/').substringBefore(' ').take(24).ifBlank { "Browser" }
            }
            val os = when {
                ua.contains("Android", true) -> "Android"
                ua.contains("iPhone", true) || ua.contains("iPad", true) || ua.contains("iPod", true) -> "iOS"
                ua.contains("Windows", true) -> "Windows"
                ua.contains("Mac OS X", true) || ua.contains("Macintosh", true) -> "macOS"
                ua.contains("CrOS", true) -> "ChromeOS"
                ua.contains("Linux", true) -> "Linux"
                else -> null
            }
            return when {
                browser == "curl" || browser == "okhttp" || browser == "Android app" -> browser
                os != null -> "$browser on $os"
                else -> browser
            }
        }
    }
}
