package dev.fiozxr.usersend.server

import android.content.Context
import dev.fiozxr.usersend.net.LAN_PROTOCOL
import dev.fiozxr.usersend.net.LanHost
import dev.fiozxr.usersend.net.LanPeerInfo
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.util.UUID

/**
 * The embedded web server. Runs entirely on-device on the local Wi-Fi /
 * hotspot network — no internet involved.
 *
 * Routes:
 *   GET  /                    → web app shell (public, contains no user data)
 *   GET  /style.css, /app.js  → web app assets (public)
 *   GET  /api/auth/challenge  → the four 3-digit pairing numbers (public)
 *   GET  /api/auth/status     → whether this client is already paired (public)
 *   POST /api/auth/pair       → submit the number highlighted on the sender (public)
 *   POST /api/auth/logout     → unpair this device
 *   GET  /api/me              → device name + this session (paired)
 *   GET  /api/sessions        → connected browser sessions (paired, app/LinkSheet)
 *   GET  /api/hosts           → UserSend devices on this network (paired)
 *   GET  /api/lan/info        → public app-to-app identity (no pairing)
 *   POST /api/lan/prepare-upload → app-to-app request (waits for Accept/Decline or Quick Save)
 *   POST /api/lan/upload      → raw app-to-app file upload with single-use token
 *   POST /api/lan/cancel      → cancel an app-to-app upload session
 *   DELETE /api/sessions/{id} → disconnect a device (paired)
 *   GET  /api/activity        → recent pairing / transfer activity (paired)
 *   GET  /api/files           → list of shared files (paired)
 *   GET  /f/{id}              → download file as attachment (paired, Range-capable)
 *   GET  /stream/{id}         → stream file inline for media playback (paired, Range)
 *   POST /api/upload          → multipart upload from browser (paired)
 *   DELETE /f/{id}            → remove a shared file (paired)
 *
 * "Paired" means a session obtained by picking the right pairing code. The
 * session token travels in the HttpOnly `usersend_session` cookie and/or the
 * `X-UserSend-Session` header.
 */
class UserSendServer(
    private val context: Context,
    private val store: TransferStore,
    private val deviceName: String,
    val auth: PairingAuth = PairingAuth(),
    port: Int,
    private val policy: ServerPolicy = ServerPolicy(),
    private val incoming: IncomingTransfers = IncomingTransfers(),
    private val deviceModel: String = android.os.Build.MODEL?.trim().orEmpty().ifEmpty { "Android" },
    private val deviceVersion: String = "",
    private val fingerprint: String = "",
    private val hostsProvider: () -> List<LanHost> = { emptyList() },
) : NanoHTTPD(port) {

    private val receiveLock = Any()

    override fun serve(session: IHTTPSession): Response {
        // Resolve the session once per request (also refreshes its "last seen" time).
        // When "Require PIN" is disabled, unpaired clients act as an open session.
        val authed = auth.authenticate(sessionToken(session))
            ?: if (!policy.pairingRequired()) {
                auth.openSession(clientIp(session), session.headers?.get("user-agent"))
            } else {
                null
            }
        // Routes whose handler reads the raw request body itself. Every other
        // request that carries a body must have it drained (or the connection
        // closed), otherwise leftover bytes would be misread as the next request
        // on a keep-alive connection.
        val handlerReadsBody = session.method == Method.POST && (
            session.uri == "/api/auth/pair" ||
                (session.uri == "/api/upload" && authed != null) ||
                session.uri == "/api/lan/prepare-upload" ||
                session.uri == "/api/lan/upload"
            )
        var handlerFailed = false
        val response = try {
            route(session, authed)
        } catch (e: Exception) {
            handlerFailed = handlerReadsBody
            json(Status.INTERNAL_ERROR, JSONObject().put("error", "Internal error: ${e.message}"))
        }
        if (handlerReadsBody) {
            // The handler consumed the body (or set "Connection: close" on early errors).
            // If it died half-way through reading, the stream state is unknown.
            if (handlerFailed) response.closeConnection(true)
        } else {
            drainRequestBodyOrClose(session, response)
        }
        return response
    }

    /** Consumes an unread request body so keep-alive framing stays intact. */
    private fun drainRequestBodyOrClose(session: IHTTPSession, response: Response) {
        val headers = session.headers ?: return
        val length = headers["content-length"]?.trim()?.toLongOrNull()
        if (length == null) {
            // Chunked / unknown-length body: we cannot know where it ends.
            val method = session.method
            if (headers["transfer-encoding"] != null ||
                method == Method.POST || method == Method.PUT || method == Method.PATCH
            ) {
                response.closeConnection(true)
            }
            return
        }
        if (length <= 0) return
        val input = session.inputStream // never close it: that would close the socket
        val buf = ByteArray(8 * 1024)
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) break
            left -= n
        }
        if (left > 0) response.closeConnection(true)
    }

    private fun route(session: IHTTPSession, authed: PairingAuth.Session?): Response {
        val uri = session.uri
        return when {
            uri == "/" || uri == "/index.html" ->
                asset("web/index.html", "text/html; charset=utf-8")
            uri == "/style.css" -> asset("web/style.css", "text/css; charset=utf-8")
            uri == "/app.js" -> asset("web/app.js", "text/javascript; charset=utf-8")
            uri == "/favicon.ico" ->
                NanoHTTPD.newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "")

            // ---- public pairing endpoints
            session.method == Method.GET && uri == "/api/auth/challenge" ->
                json(
                    challengeJson(auth.currentChallenge)
                        .put("blocked", auth.isBlocked(clientIp(session))),
                )
            session.method == Method.GET && uri == "/api/auth/status" -> {
                val obj = JSONObject().put("device", deviceName)
                if (authed != null) {
                    obj.put("paired", true)
                        .put("you", sessionJson(authed, authed.id))
                        .put("sessionCount", auth.sessions().size)
                } else {
                    obj.put("paired", false)
                }
                json(obj)
            }
            session.method == Method.POST && uri == "/api/auth/pair" ->
                handlePair(session)
            session.method == Method.POST && uri == "/api/auth/logout" -> {
                if (authed != null) auth.logout(authed)
                json(JSONObject().put("ok", true)).apply {
                    addHeader("Set-Cookie", sessionCookie("", 0))
                }
            }

            // ---- app-to-app LAN endpoints (approval/tokens instead of browser pairing)
            uri.startsWith("/api/lan/") -> lanApi(session, uri)

            // ---- paired endpoints
            uri.startsWith("/api/") || uri.startsWith("/f/") || uri.startsWith("/stream/") -> {
                if (authed != null) {
                    api(session, uri, authed)
                } else {
                    json(
                        Status.FORBIDDEN,
                        JSONObject()
                            .put("error", "Forbidden: pair this device first")
                            .put("pairing", true),
                    )
                }
            }
            else -> NanoHTTPD.newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "Not found")
        }
    }

    private fun api(session: IHTTPSession, uri: String, authed: PairingAuth.Session): Response {
        return when {
            session.method == Method.GET && uri == "/api/me" ->
                json(
                    JSONObject()
                        .put("device", deviceName)
                        .put("serverTime", System.currentTimeMillis())
                        .put("you", sessionJson(authed, authed.id))
                        .put("sessionCount", auth.sessions().size),
                )

            session.method == Method.GET && uri == "/api/sessions" -> {
                val arr = JSONArray()
                auth.sessions().sortedBy { it.connectedAt }.forEach { arr.put(sessionJson(it, authed.id)) }
                json(JSONObject().put("device", deviceName).put("items", arr))
            }

            session.method == Method.DELETE && uri.startsWith("/api/sessions/") -> {
                val targetId = uri.removePrefix("/api/sessions/")
                if (targetId.isEmpty() || targetId.contains('/')) {
                    json(JSONObject().put("ok", true).put("removed", false))
                } else if (targetId == authed.id) {
                    val removed = auth.revoke(targetId, by = null)
                    json(JSONObject().put("ok", true).put("removed", removed).put("you", true)).apply {
                        if (removed) addHeader("Set-Cookie", sessionCookie("", 0))
                    }
                } else {
                    val removed = auth.revoke(targetId, by = authed)
                    json(JSONObject().put("ok", true).put("removed", removed))
                }
            }

            session.method == Method.GET && uri == "/api/activity" -> {
                val arr = JSONArray()
                auth.state.value.activity.take(ACTIVITY_RESPONSE_LIMIT).forEach { a ->
                    arr.put(
                        JSONObject()
                            .put("id", a.id)
                            .put("at", a.at)
                            .put("kind", a.kind)
                            .put("text", a.text),
                    )
                }
                json(JSONObject().put("items", arr))
            }

            session.method == Method.GET && uri == "/api/hosts" -> {
                val arr = JSONArray()
                val ownIp = dev.fiozxr.usersend.net.LanIp.find() ?: "127.0.0.1"
                arr.put(
                    JSONObject()
                        .put("alias", deviceName)
                        .put("host", ownIp)
                        .put("port", listeningPort)
                        .put("deviceModel", deviceModel)
                        .put("version", deviceVersion)
                        .put("current", true),
                )
                // mDNS can announce the same device several times (one per
                // interface address / re-registration). Collapse by identity:
                // fingerprint first, then host:port, and never show ourselves.
                val seen = HashSet<String>()
                seen += "addr:$ownIp:$listeningPort"
                if (fingerprint.isNotBlank()) seen += "fp:$fingerprint"
                hostsProvider().forEach { h ->
                    val addrKey = "addr:${h.host}:${h.port}"
                    val fpKey = h.fingerprint.takeIf { it.isNotBlank() }?.let { "fp:$it" }
                    if (addrKey in seen || (fpKey != null && fpKey in seen)) return@forEach
                    seen += addrKey
                    if (fpKey != null) seen += fpKey
                    arr.put(
                        JSONObject()
                            .put("alias", h.alias)
                            .put("host", h.host)
                            .put("port", h.port)
                            .put("deviceModel", h.deviceModel)
                            .put("version", h.version)
                            .put("current", false),
                    )
                }
                json(JSONObject().put("items", arr))
            }

            session.method == Method.GET && uri == "/api/files" -> {
                val arr = JSONArray()
                store.list().forEach {
                    arr.put(
                        JSONObject()
                            .put("id", it.id)
                            .put("name", it.name)
                            .put("size", it.size)
                            .put("mime", it.mime),
                    )
                }
                json(JSONObject().put("items", arr).put("device", deviceName))
            }

            session.method == Method.GET && uri.startsWith("/f/") ->
                serveFile(session, uri.removePrefix("/f/"), attach = true, authed)

            session.method == Method.GET && uri.startsWith("/stream/") ->
                serveFile(session, uri.removePrefix("/stream/"), attach = false, authed)

            session.method == Method.POST && uri == "/api/upload" ->
                handleUpload(session, authed)

            session.method == Method.DELETE && uri.startsWith("/f/") -> {
                val removed = store.get(uri.removePrefix("/f/"))
                store.remove(uri.removePrefix("/f/"))
                if (removed != null) auth.log("remove", authed, "removed shared file ${removed.name}")
                json(JSONObject().put("ok", true))
            }

            else -> json(Status.NOT_FOUND, JSONObject().put("error", "Not found"))
        }
    }

    // ----------------------------------------------------------- app-to-app

    private fun lanApi(session: IHTTPSession, uri: String): Response = when {
        session.method == Method.GET && uri == "/api/lan/info" -> json(
            JSONObject()
                .put("alias", deviceName)
                .put("deviceModel", deviceModel)
                .put("version", deviceVersion)
                .put("fingerprint", fingerprint)
                .put("protocol", LAN_PROTOCOL)
                .put("port", listeningPort),
        )

        session.method == Method.POST && uri == "/api/lan/prepare-upload" -> handleLanPrepare(session)

        session.method == Method.POST && uri == "/api/lan/upload" -> handleLanUpload(session)

        session.method == Method.POST && uri == "/api/lan/cancel" -> {
            val sid = session.headers?.get("x-usersend-transfer")?.trim().orEmpty()
            if (sid.isNotEmpty()) incoming.cancel(sid)
            json(JSONObject().put("ok", true))
        }

        else -> json(Status.NOT_FOUND, JSONObject().put("error", "Not found"))
    }

    private fun handleLanPrepare(session: IHTTPSession): Response {
        val bodySize = session.headers?.get("content-length")?.trim()?.toLongOrNull()
            ?: return json(Status.LENGTH_REQUIRED, JSONObject().put("error", "Content-Length required"))
                .apply { closeConnection(true) }
        if (bodySize < 0 || bodySize > MAX_LAN_BODY) {
            return json(Status.PAYLOAD_TOO_LARGE, JSONObject().put("error", "Request too large"))
                .apply { closeConnection(true) }
        }
        val raw = readBodyFully(session, bodySize.toInt())
        val obj = runCatching { JSONObject(String(raw, Charsets.UTF_8)) }.getOrNull()
            ?: return badRequest("Expected a JSON body")
        val infoObj = obj.optJSONObject("info") ?: return badRequest("Missing sender info")
        val protocol = infoObj.optInt("protocol", 0)
        if (protocol != LAN_PROTOCOL) {
            return json(
                Status.BAD_REQUEST,
                JSONObject().put("error", "Unsupported protocol version ($protocol)").put("protocol", LAN_PROTOCOL),
            )
        }
        val sender = LanPeerInfo(
            alias = infoObj.optString("alias").trim().take(80).ifBlank { "Nearby device" },
            deviceModel = infoObj.optString("deviceModel").trim().take(80),
            fingerprint = infoObj.optString("fingerprint").trim().take(64),
            version = infoObj.optString("version").trim().take(40),
            port = infoObj.optInt("port", 0).coerceIn(0, 65535),
            ip = clientIp(session),
        )
        val filesArr = obj.optJSONArray("files") ?: return badRequest("Missing files")
        if (filesArr.length() == 0 || filesArr.length() > MAX_LAN_FILES) {
            return badRequest("Invalid number of files")
        }
        val files = ArrayList<LanFileMeta>()
        val usedIds = HashSet<String>()
        for (i in 0 until filesArr.length()) {
            val f = filesArr.optJSONObject(i) ?: return badRequest("Invalid file entry")
            val id = f.optString("id").trim()
            if (!FILE_ID.matches(id) || !usedIds.add(id)) return badRequest("Invalid file id")
            val safe = cleanFileName(f.optString("fileName"))
            val size = f.optLong("size", -1L)
            if (size < 0) return badRequest("Invalid file size")
            val mime = f.optString("mime").trim().take(120).ifBlank { "application/octet-stream" }
            files += LanFileMeta(id, safe, size, mime)
        }
        val request = IncomingRequest(
            id = UUID.randomUUID().toString().take(8),
            sender = sender,
            files = files,
            receivedAt = System.currentTimeMillis(),
        )
        val auto = policy.autoAcceptLan(sender) || incoming.isTrusted(sender)
        if (!auto) {
            notifyTransfer(
                "Incoming transfer",
                "${sender.alias} wants to send ${files.size} file(s) — open UserSend to accept",
            )
        }
        val approval = if (auto) LanApproval.Accepted else incoming.requestApproval(request)
        return when (approval) {
            LanApproval.Accepted -> {
                val (sessionId, tokens) = incoming.openSession(request)
                val tokenObj = JSONObject()
                tokens.forEach { (fileId, token) -> tokenObj.put(fileId, token) }
                json(
                    JSONObject()
                        .put("sessionId", sessionId)
                        .put("tokens", tokenObj)
                        .put("device", deviceName),
                )
            }
            LanApproval.Declined -> json(
                Status.FORBIDDEN,
                JSONObject().put("error", "Transfer declined").put("declined", true),
            )
            LanApproval.TimedOut -> json(
                Status.REQUEST_TIMEOUT,
                JSONObject().put("error", "Timed out waiting for acceptance").put("timeout", true),
            )
        }
    }

    private fun handleLanUpload(session: IHTTPSession): Response {
        val sessionId = session.headers?.get("x-usersend-transfer")?.trim().orEmpty()
        val fileId = session.headers?.get("x-usersend-file")?.trim().orEmpty()
        val token = session.headers?.get("x-usersend-token")?.trim().orEmpty()
        val bodySize = session.headers?.get("content-length")?.trim()?.toLongOrNull()
        if (sessionId.isEmpty() || fileId.isEmpty() || token.isEmpty()) {
            return json(Status.FORBIDDEN, JSONObject().put("error", "Missing transfer credentials"))
                .apply { closeConnection(true) }
        }
        if (bodySize == null || bodySize < 0) {
            return json(Status.LENGTH_REQUIRED, JSONObject().put("error", "Content-Length required"))
                .apply { closeConnection(true) }
        }
        val authorized = incoming.authorizeUpload(sessionId, fileId, token)
            ?: return json(Status.FORBIDDEN, JSONObject().put("error", "Invalid or expired transfer token"))
                .apply { closeConnection(true) }
        val meta = authorized.meta
        if (bodySize != meta.size) {
            incoming.failProgress(sessionId)
            return json(
                Status.BAD_REQUEST,
                JSONObject().put("error", "Size mismatch (expected ${meta.size}, got $bodySize)"),
            ).apply { closeConnection(true) }
        }
        val temp = File(store.receivedDir, ".incoming-${sessionId.take(12)}-$fileId.part")
        try {
            val input = session.inputStream
            var unreported = 0L
            temp.outputStream().buffered().use { out ->
                val buf = ByteArray(64 * 1024)
                var left = bodySize
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    left -= n
                    unreported += n
                    // Throttle UI updates: publish roughly every 256 KiB.
                    if (unreported >= 256 * 1024) {
                        incoming.recordBytes(sessionId, fileId, unreported)
                        unreported = 0
                    }
                }
                if (unreported > 0) incoming.recordBytes(sessionId, fileId, unreported)
                if (left > 0) throw java.io.IOException("Truncated upload")
            }
        } catch (e: Exception) {
            temp.delete()
            incoming.failProgress(sessionId)
            return json(Status.BAD_REQUEST, JSONObject().put("error", "Upload failed"))
                .apply { closeConnection(true) }
        }
        val sender = authorized.sender
        val target: File
        synchronized(receiveLock) {
            target = uniqueLanTarget(meta.fileName)
            if (!temp.renameTo(target)) {
                runCatching { temp.copyTo(target, overwrite = false) }
                temp.delete()
            }
        }
        if (!target.isFile) {
            incoming.failProgress(sessionId)
            return json(Status.INTERNAL_ERROR, JSONObject().put("error", "Could not save file"))
        }
        incoming.markFileSaved(sessionId, target.name)
        incoming.trust(sender)
        store.notifyUploadsChanged()
        val actor = PairingAuth.Session(
            id = sender.fingerprint.take(16).ifBlank { "lan-device" },
            token = "",
            label = sender.alias.ifBlank { "UserSend app" },
            ip = sender.ip.ifBlank { clientIp(session) },
            connectedAt = System.currentTimeMillis(),
        )
        auth.log("upload", actor, "received ${target.name} via UserSend app")
        policy.onUploaded(listOf(target), actor)
        if (!policy.autoFinish()) {
            notifyTransfer("Received from ${sender.alias}", "${target.name} saved")
        }
        return json(
            JSONObject()
                .put("ok", true)
                .put("name", target.name)
                .put("size", bodySize),
        )
    }

    private fun cleanFileName(raw: String): String {
        var name = raw.replace("\\", "/").substringAfterLast('/').trim()
        name = name.replace(Regex("[\\x00-\\x1f]"), "")
        if (name.isEmpty() || name == "." || name == "..") name = "download"
        return name.take(200)
    }

    private fun uniqueLanTarget(name: String): File {
        var candidate = name
        var i = 1
        while (File(store.receivedDir, candidate).exists()) {
            val dot = name.lastIndexOf('.')
            candidate = if (dot > 0) name.substring(0, dot) + "_$i" + name.substring(dot)
            else name + "_$i"
            i++
        }
        return File(store.receivedDir, candidate)
    }

    private fun notifyTransfer(title: String, text: String) {
        runCatching {
            val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return@runCatching
            nm.notify(
                dev.fiozxr.usersend.notif.Notifs.NOTIF_DONE,
                dev.fiozxr.usersend.notif.Notifs.transferDone(context, title, text),
            )
        }
    }

    // ------------------------------------------------------------------ auth

    private fun challengeJson(c: PairingAuth.Challenge): JSONObject = JSONObject()
        .put("challengeId", c.id)
        .put("options", JSONArray(c.options))
        .put("device", deviceName)

    private fun sessionJson(s: PairingAuth.Session, currentId: String): JSONObject = JSONObject()
        .put("id", s.id)
        .put("label", s.label)
        .put("ip", s.ip)
        .put("connectedAt", s.connectedAt)
        .put("lastSeenAt", s.lastSeenAt)
        .put("requests", s.requests)
        .put("favourite", s.favourite)
        .put("current", s.id == currentId)

    private fun handlePair(session: IHTTPSession): Response {
        val bodySize = session.headers?.get("content-length")?.trim()?.toLongOrNull()
            ?: return json(Status.LENGTH_REQUIRED, JSONObject().put("error", "Content-Length required"))
                .apply { closeConnection(true) }
        if (bodySize < 0 || bodySize > MAX_PAIR_BODY) {
            return json(Status.PAYLOAD_TOO_LARGE, JSONObject().put("error", "Request too large"))
                .apply { closeConnection(true) }
        }
        val raw = readBodyFully(session, bodySize.toInt())
        val obj = runCatching { JSONObject(String(raw, Charsets.UTF_8)) }.getOrNull()
            ?: return badRequest("Expected a JSON body")
        val choice = obj.opt("choice")?.toString()?.trim().orEmpty()
        val challengeId = obj.optString("challengeId", "").ifBlank { null }
        val ip = clientIp(session)
        val userAgent = session.headers?.get("user-agent")
        return when (val result = auth.pair(ip, userAgent, challengeId, choice)) {
            is PairingAuth.PairResult.Success -> {
                val s = result.session
                json(
                    JSONObject()
                        .put("ok", true)
                        .put("session", s.token)
                        .put("device", deviceName)
                        .put("you", sessionJson(s, s.id))
                        .put("maxAge", SESSION_TTL_SEC),
                ).apply { addHeader("Set-Cookie", sessionCookie(s.token, SESSION_TTL_SEC)) }
            }
            is PairingAuth.PairResult.Wrong -> json(
                Status.UNAUTHORIZED,
                challengeWith(JSONObject(), result.newChallenge)
                    .put("ok", false)
                    .put("error", "Wrong number")
                    .put("attemptsLeft", result.attemptsLeft),
            ).apply {
                // RFC 9110: a 401 must carry a challenge; some HTTP clients also
                // surface the JSON body only when this header is present.
                addHeader("WWW-Authenticate", "Pairing realm=\"UserSend\"")
            }
            is PairingAuth.PairResult.Stale -> json(
                Status.CONFLICT,
                challengeWith(JSONObject(), result.newChallenge)
                    .put("ok", false)
                    .put("stale", true)
                    .put("error", "Code changed — check the sender's screen"),
            )
            is PairingAuth.PairResult.Blocked -> json(
                Status.TOO_MANY_REQUESTS,
                challengeWith(JSONObject(), result.newChallenge)
                    .put("ok", false)
                    .put("blocked", true)
                    .put("error", "Blocked after $MAX_PAIR_ATTEMPTS wrong attempts — unblock this device in UserSend → Settings"),
            )
            is PairingAuth.PairResult.Invalid -> json(
                Status.BAD_REQUEST,
                challengeWith(JSONObject(), auth.currentChallenge)
                    .put("ok", false)
                    .put("error", result.message),
            )
        }
    }

    private fun challengeWith(obj: JSONObject, c: PairingAuth.Challenge): JSONObject = obj
        .put("challengeId", c.id)
        .put("options", JSONArray(c.options))

    private fun sessionCookie(token: String, maxAgeSec: Int): String =
        "$COOKIE_NAME=$token; Path=/; HttpOnly; SameSite=Lax; Max-Age=$maxAgeSec"

    private fun sessionToken(session: IHTTPSession): String? {
        val fromHeader = session.headers?.get(HEADER_SESSION)?.trim()
        if (!fromHeader.isNullOrEmpty()) return fromHeader
        val cookieHeader = session.headers?.get("cookie")?.trim().orEmpty()
        if (cookieHeader.isEmpty()) return null
        for (part in cookieHeader.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            if (part.substring(0, eq).trim() == COOKIE_NAME) {
                val value = part.substring(eq + 1).trim().trim('"')
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }

    private fun clientIp(session: IHTTPSession): String =
        session.remoteIpAddress?.takeIf { it.isNotBlank() } ?: "unknown"

    /** Reads exactly [length] bytes; the socket stream is left open on purpose. */
    private fun readBodyFully(session: IHTTPSession, length: Int): ByteArray {
        val out = ByteArray(length)
        var off = 0
        val input = session.inputStream
        while (off < length) {
            val n = input.read(out, off, length - off)
            if (n < 0) break
            off += n
        }
        return if (off == length) out else out.copyOf(off)
    }

    // ------------------------------------------------------------------ files

    private fun serveFile(
        session: IHTTPSession,
        id: String,
        attach: Boolean,
        authed: PairingAuth.Session,
    ): Response {
        val item = store.get(id)
            ?: return NanoHTTPD.newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "Missing file")
        val stream = store.openInputStream(item)
            ?: return NanoHTTPD.newFixedLengthResponse(Status.GONE, "text/plain", "Source unavailable")

        // Log once per transfer: the opening request (no Range header, or one that
        // starts at byte 0). Seeks and resume chunks are the same transfer.
        val rangeHeader = session.headers?.get("range")
        val opening = rangeHeader == null ||
            (rangeHeader.startsWith("bytes=") && rangeHeader.removePrefix("bytes=").trim().startsWith("0-"))
        if (opening) {
            if (attach) auth.log("download", authed, "downloaded ${item.name}")
            else auth.log("stream", authed, "started streaming ${item.name}")
        }

        val mime = item.mime.ifBlank { "application/octet-stream" }
        // Response headers are ASCII, so the plain filename parameter is kept
        // ASCII-only; the real (possibly Unicode) name travels in RFC 5987 filename*.
        val fallbackName = buildString {
            for (ch in item.name) {
                when {
                    ch == '"' || ch == '\\' -> Unit
                    ch.code in 0x20..0x7e -> append(ch)
                    else -> append('_')
                }
            }
        }.trim().ifEmpty { "download" }
        val encodedName = URLEncoder.encode(item.name, "UTF-8").replace("+", "%20")
        val disposition = (if (attach) "attachment" else "inline") +
            "; filename=\"$fallbackName\"; filename*=UTF-8''$encodedName"

        // Unknown size (some content providers) → chunked response, no seeking.
        // A known zero-byte file is still served with an exact Content-Length.
        if (item.size < 0) {
            return NanoHTTPD.newChunkedResponse(Status.OK, mime, stream).apply {
                addHeader("Content-Disposition", disposition)
            }
        }

        val range = rangeHeader
        if (range != null && range.startsWith("bytes=")) {
            val parsed = parseRange(range.removePrefix("bytes=").trim().substringBefore(","), item.size)
            if (parsed == null) {
                stream.close()
                return NanoHTTPD.newFixedLengthResponse(
                    Status.RANGE_NOT_SATISFIABLE, "text/plain", "",
                ).apply {
                    addHeader("Content-Range", "bytes */${item.size}")
                }
            }
            val (start, end) = parsed
            if (!skipFully(stream, start)) {
                stream.close()
                return NanoHTTPD.newFixedLengthResponse(Status.GONE, "text/plain", "Source unavailable")
            }
            return NanoHTTPD.newFixedLengthResponse(Status.PARTIAL_CONTENT, mime, stream, end - start + 1)
                .apply {
                    addHeader("Content-Range", "bytes $start-$end/${item.size}")
                    addHeader("Accept-Ranges", "bytes")
                    addHeader("Content-Disposition", disposition)
                }
        }

        return NanoHTTPD.newFixedLengthResponse(Status.OK, mime, stream, item.size).apply {
            addHeader("Accept-Ranges", "bytes")
            addHeader("Content-Disposition", disposition)
        }
    }

    /** Skips exactly [count] bytes; [InputStream.skip] is allowed to skip fewer. */
    private fun skipFully(stream: java.io.InputStream, count: Long): Boolean {
        var left = count
        while (left > 0) {
            val skipped = stream.skip(left)
            if (skipped > 0) {
                left -= skipped
                continue
            }
            if (stream.read() < 0) return false
            left--
        }
        return true
    }

    /** Parses a single range spec like "0-499", "500-" or "-1000". */
    private fun parseRange(spec: String, size: Long): Pair<Long, Long>? {
        if (spec.isEmpty()) return null
        if (spec.startsWith("-")) {
            val suffix = spec.drop(1).toLongOrNull() ?: return null
            if (suffix <= 0) return null
            val start = (size - suffix).coerceAtLeast(0)
            return start to size - 1
        }
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val start = spec.substring(0, dash).toLongOrNull() ?: return null
        if (start >= size) return null
        val endStr = spec.substring(dash + 1)
        val end = if (endStr.isEmpty()) {
            size - 1
        } else {
            endStr.toLongOrNull()?.coerceAtMost(size - 1) ?: return null
        }
        if (end < start) return null
        return start to end
    }

    // ----------------------------------------------------------------- upload

    private fun handleUpload(session: IHTTPSession, authed: PairingAuth.Session): Response {
        // NanoHTTPD 2.3.1 exposes the raw socket stream, so the body must be
        // read for exactly Content-Length bytes (reading to EOF would hang on
        // keep-alive connections). Chunked request bodies are not supported.
        val bodySize = session.headers?.get("content-length")?.trim()?.toLongOrNull()
            ?: return json(Status.LENGTH_REQUIRED, JSONObject().put("error", "Content-Length required"))
                .apply { closeConnection(true) }

        if (!policy.allowUpload(authed)) {
            // Drain the body so the connection stays in sync, then refuse politely.
            val input = session.inputStream
            val buf = ByteArray(64 * 1024)
            var left = bodySize
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                left -= n
            }
            return json(
                Status.FORBIDDEN,
                JSONObject()
                    .put("error", "Uploads are paused by the phone (Quick Save is off for this device)")
                    .put("paused", true),
            )
        }

        // Spool the whole body to a temp file first, then validate/parse it from
        // disk. Reading the body up front keeps the connection in sync: every
        // early error below is returned only after the request body is consumed,
        // and the socket stream must NOT be closed here (closing the input stream
        // closes the socket before NanoHTTPD can send the response).
        val spool = File.createTempFile("upload", ".tmp", context.cacheDir)
        try {
            val input = session.inputStream
            spool.outputStream().buffered().use { out ->
                val buf = ByteArray(64 * 1024)
                var left = bodySize
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
            }

            val contentType = session.headers?.get("content-type")
                ?: return badRequest("Missing Content-Type")
            val boundary = Regex("boundary=(.+)", RegexOption.IGNORE_CASE)
                .find(contentType)?.groupValues?.get(1)?.trim('"')
                ?: return badRequest("Multipart boundary missing")

            return parseSpool(spool, boundary, authed)
        } finally {
            spool.delete()
        }
    }

    private fun parseSpool(spool: File, boundary: String, authed: PairingAuth.Session): Response {
        val raf = RandomAccessFile(spool, "r")
        val results = JSONArray()
        val saved = mutableListOf<File>()
        var malformed = false
        try {
            val firstDelim = "--$boundary".toByteArray(Charsets.ISO_8859_1)
            var pos = indexOf(raf, firstDelim, 0)
            if (pos < 0) return badRequest("Malformed multipart body")
            pos += firstDelim.size

            val headerEndSeq = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
            val partDelim = "\r\n--$boundary".toByteArray(Charsets.ISO_8859_1)

            // The body ends at the closing delimiter "--boundary--" (an empty
            // multipart body is just that closing delimiter).
            while (!isClosingDelimiter(raf, pos)) {
                val headersEnd = indexOf(raf, headerEndSeq, pos)
                if (headersEnd < 0) {
                    malformed = true
                    break
                }
                // Browsers send multipart part headers (incl. filenames) as UTF-8.
                val headerBlock = String(readRange(raf, pos, headersEnd), Charsets.UTF_8)
                val dispositionLine = Regex("Content-Disposition:\\s*(.+)", RegexOption.IGNORE_CASE)
                    .find(headerBlock)?.groupValues?.get(1) ?: ""
                val filename = Regex("filename=\"([^\"]*)\"")
                    .find(dispositionLine)?.groupValues?.get(1)

                val bodyStart = headersEnd + headerEndSeq.size
                val nextDelim = indexOf(raf, partDelim, bodyStart)
                if (nextDelim < 0) {
                    // Truncated body: the client went away before the closing boundary.
                    malformed = true
                    break
                }

                if (filename != null) {
                    val safe = sanitizeFilename(filename)
                    val outFile = File(store.receivedDir, safe)
                    val length = nextDelim - bodyStart
                    raf.seek(bodyStart)
                    outFile.outputStream().buffered().use { out ->
                        var left = length
                        val buf = ByteArray(64 * 1024)
                        while (left > 0) {
                            val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            left -= n
                        }
                    }
                    saved += outFile
                    results.put(
                        JSONObject()
                            .put("name", safe)
                            .put("size", length)
                            .put("path", outFile.absolutePath),
                    )
                }

                pos = nextDelim + partDelim.size
            }
        } finally {
            raf.close()
        }

        if (malformed) {
            // Don't leave half an upload behind.
            saved.forEach { it.delete() }
            return badRequest("Malformed multipart body")
        }

        if (results.length() > 0) {
            store.notifyUploadsChanged()
            val names = (0 until results.length()).joinToString(", ") { results.getJSONObject(it).getString("name") }
            auth.log("upload", authed, "uploaded ${results.length()} file(s): $names")
            policy.onUploaded(saved.toList(), authed)
            if (!policy.autoFinish()) {
                val nm = context.getSystemService(android.app.NotificationManager::class.java)
                nm.notify(
                    dev.fiozxr.usersend.notif.Notifs.NOTIF_DONE,
                    dev.fiozxr.usersend.notif.Notifs.transferDone(
                        context, "Upload received", "${results.length()} file(s) saved",
                    ),
                )
            }
        }
        return json(JSONObject().put("ok", true).put("files", results))
    }

    private fun isClosingDelimiter(raf: RandomAccessFile, pos: Long): Boolean {
        if (pos + 2 > raf.length()) return false
        return readRange(raf, pos, pos + 2).contentEquals("--".toByteArray(Charsets.ISO_8859_1))
    }

    private fun sanitizeFilename(raw: String): String {
        var name = raw.replace("\\", "/").substringAfterLast('/').trim()
        name = name.replace(Regex("[\\x00-\\x1f]"), "")
        if (name.isEmpty() || name == "." || name == "..") name = "download"
        var candidate = name
        var i = 1
        while (File(store.receivedDir, candidate).exists()) {
            val dot = name.lastIndexOf('.')
            candidate = if (dot > 0) name.substring(0, dot) + "_$i" + name.substring(dot)
            else name + "_$i"
            i++
        }
        return candidate
    }

    // ------------------------------------------------------------------ misc

    private fun asset(path: String, mime: String): Response {
        val bytes = runCatching { context.assets.open(path).use { it.readBytes() } }
            .getOrNull() ?: return NanoHTTPD.newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "Missing asset")
        return NanoHTTPD.newFixedLengthResponse(Status.OK, mime, bytes.inputStream(), bytes.size.toLong()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun json(obj: JSONObject): Response = json(Status.OK, obj)

    private fun json(status: Status, obj: JSONObject): Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", obj.toString()).apply {
            addHeader("Access-Control-Allow-Origin", "*")
            addHeader("Cache-Control", "no-store")
        }

    private fun badRequest(message: String): Response =
        json(Status.BAD_REQUEST, JSONObject().put("error", message))

    /** Scans [raf] from [start] for [needle]; returns its absolute position or -1. */
    private fun indexOf(raf: RandomAccessFile, needle: ByteArray, start: Long): Long {
        if (needle.isEmpty()) return start
        val buf = ByteArray(32 * 1024)
        val overlapSize = needle.size - 1
        val overlap = ByteArray(overlapSize)
        var overlapLen = 0
        var filePos = start
        while (true) {
            raf.seek(filePos)
            val n = raf.read(buf)
            if (n <= 0) return -1
            val search = ByteArray(overlapLen + n)
            System.arraycopy(overlap, 0, search, 0, overlapLen)
            System.arraycopy(buf, 0, search, overlapLen, n)
            var i = 0
            while (i + needle.size <= search.size) {
                var match = true
                for (j in needle.indices) {
                    if (search[i + j] != needle[j]) {
                        match = false
                        break
                    }
                }
                if (match) return filePos + i - overlapLen
                i++
            }
            val keep = minOf(overlapSize, search.size)
            System.arraycopy(search, search.size - keep, overlap, 0, keep)
            overlapLen = keep
            filePos += n
        }
    }

    private fun readRange(raf: RandomAccessFile, start: Long, end: Long): ByteArray {
        val len = (end - start).toInt().coerceAtLeast(0)
        val bytes = ByteArray(len)
        if (len > 0) {
            raf.seek(start)
            raf.readFully(bytes)
        }
        return bytes
    }

    companion object {
        const val COOKIE_NAME = "usersend_session"
        const val HEADER_SESSION = "x-usersend-session"
        const val SESSION_TTL_SEC = 12 * 60 * 60
        private const val MAX_PAIR_BODY = 4 * 1024L
        private const val MAX_LAN_BODY = 2 * 1024 * 1024L
        private const val MAX_LAN_FILES = 500
        private const val MAX_PAIR_ATTEMPTS = 3
        private const val ACTIVITY_RESPONSE_LIMIT = 50
        private val FILE_ID = Regex("[A-Za-z0-9_-]{1,64}")
    }
}
