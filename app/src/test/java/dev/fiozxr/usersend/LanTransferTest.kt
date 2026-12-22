package dev.fiozxr.usersend

import android.net.Uri
import dev.fiozxr.usersend.net.LAN_PROTOCOL
import dev.fiozxr.usersend.net.LanHost
import dev.fiozxr.usersend.net.LanIdentity
import dev.fiozxr.usersend.net.LanIp
import dev.fiozxr.usersend.net.LanPeerInfo
import dev.fiozxr.usersend.net.LanSendResult
import dev.fiozxr.usersend.net.LanSender
import dev.fiozxr.usersend.net.LanTarget
import dev.fiozxr.usersend.net.shouldAutoAcceptLan
import dev.fiozxr.usersend.server.IncomingRequest
import dev.fiozxr.usersend.server.IncomingTransfers
import dev.fiozxr.usersend.server.LanApproval
import dev.fiozxr.usersend.server.LanFileMeta
import dev.fiozxr.usersend.server.PairingAuth
import dev.fiozxr.usersend.server.ServerPolicy
import dev.fiozxr.usersend.server.SharedItem
import dev.fiozxr.usersend.server.TransferStore
import dev.fiozxr.usersend.server.UserSendServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * End-to-end checks for the app-to-app LAN protocol: public /api/lan/info,
 * prepare-upload waiting for Accept/Decline (or auto-accept), tokenised raw
 * uploads, Quick Save policy, and the LanSender client against a real server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LanTransferTest {

    private lateinit var app: UsersendApplication
    private lateinit var store: TransferStore
    private val servers = ArrayList<UserSendServer>()
    private val executors = ArrayList<ExecutorService>()

    private val senderInfo: JSONObject
        get() = JSONObject()
            .put("alias", "Sender Phone")
            .put("deviceModel", "Pixel 9")
            .put("fingerprint", "senderfp12345678")
            .put("version", "0.4.0-beta")
            .put("port", 5511)
            .put("protocol", LAN_PROTOCOL)

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as UsersendApplication
        store = app.store
        store.receivedDir.listFiles()?.forEach { it.delete() }
    }

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop() } }
        servers.clear()
        executors.forEach { it.shutdownNow() }
        executors.clear()
    }

    // ---------------------------------------------------------------- helpers

    private data class Resp(val code: Int, val body: String) {
        fun json(): JSONObject = JSONObject(body)
        fun bytes(): ByteArray = body.toByteArray(Charsets.ISO_8859_1)
    }

    private data class RawResp(val code: Int, val bytes: ByteArray) {
        fun text(): String = String(bytes, Charsets.UTF_8)
        fun json(): JSONObject = JSONObject(text())
    }

    private fun rawSend(
        base: String,
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ): RawResp {
        // Buffered (non-streaming) mode so JDK keeps error bodies readable.
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.instanceFollowRedirects = false
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (body != null) {
            conn.setRequestProperty("Content-Length", body.size.toString())
            conn.doOutput = true
            conn.outputStream.use { it.write(body) }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            RawResp(code, stream?.use { it.readBytes() } ?: ByteArray(0))
        } finally {
            conn.disconnect()
        }
    }

    private fun resp(base: String, method: String, path: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null): Resp {
        val r = rawSend(base, method, path, headers, body)
        return Resp(r.code, String(r.bytes, Charsets.UTF_8))
    }

    private fun startServer(
        incoming: IncomingTransfers = IncomingTransfers(),
        autoAccept: (LanPeerInfo) -> Boolean = { false },
        pairingRequired: Boolean = true,
        onUploaded: (List<File>) -> Unit = {},
        hosts: () -> List<LanHost> = { emptyList() },
        deviceModel: String = "Pixel 9",
        version: String = "0.4.0-beta",
        fingerprint: String = "receiverfp123456",
    ): UserSendServer {
        val server = UserSendServer(
            app,
            store,
            "Lan-Test",
            PairingAuth(),
            0,
            ServerPolicy(
                pairingRequired = { pairingRequired },
                autoFinish = { true },
                onUploaded = { files, _ -> onUploaded(files) },
                autoAcceptLan = autoAccept,
            ),
            incoming = incoming,
            deviceModel = deviceModel,
            deviceVersion = version,
            fingerprint = fingerprint,
            hostsProvider = hosts,
        )
        servers += server
        server.start(10_000, false)
        return server
    }

    private fun prepareJson(files: List<Triple<String, String, Long>>, info: JSONObject = senderInfo): JSONObject {
        val arr = JSONArray()
        files.forEach { (id, name, size) ->
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("fileName", name)
                    .put("size", size)
                    .put("mime", "application/octet-stream"),
            )
        }
        return JSONObject().put("info", info).put("files", arr)
    }

    private fun prepare(base: String, json: JSONObject): Resp =
        resp(
            base,
            "POST",
            "/api/lan/prepare-upload",
            mapOf("Content-Type" to "application/json"),
            json.toString().toByteArray(Charsets.UTF_8),
        )

    private fun prepareAsync(base: String, json: JSONObject): java.util.concurrent.Future<Resp> {
        val ex = Executors.newSingleThreadExecutor()
        executors += ex
        return ex.submit<Resp> { prepare(base, json) }
    }

    private fun upload(
        base: String,
        sessionId: String,
        fileId: String,
        token: String,
        body: ByteArray,
        mime: String = "application/octet-stream",
    ): Resp = resp(
        base,
        "POST",
        "/api/lan/upload",
        mapOf(
            "X-UserSend-Transfer" to sessionId,
            "X-UserSend-File" to fileId,
            "X-UserSend-Token" to token,
            "Content-Type" to mime,
        ),
        body,
    )

    private fun waitForPending(incoming: IncomingTransfers, timeoutMs: Long = 5000): IncomingRequest {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            incoming.pendingRequests.value.firstOrNull()?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("No pending incoming transfer appeared")
    }

    // ------------------------------------------------------------------ tests

    @Test
    fun lanInfoIsPublicAndPrepareAcceptsThenUploadsWithTokens() {
        val incoming = IncomingTransfers()
        val uploaded = ArrayList<File>()
        val server = startServer(incoming = incoming, onUploaded = { uploaded += it })
        val base = "http://127.0.0.1:${server.listeningPort}"

        // /api/lan/info needs no browser pairing.
        val info = resp(base, "GET", "/api/lan/info")
        assertEquals(200, info.code)
        val infoJson = info.json()
        assertEquals("Lan-Test", infoJson.getString("alias"))
        assertEquals("Pixel 9", infoJson.getString("deviceModel"))
        assertEquals("0.4.0-beta", infoJson.getString("version"))
        assertEquals("receiverfp123456", infoJson.getString("fingerprint"))
        assertEquals(LAN_PROTOCOL, infoJson.getInt("protocol"))
        assertEquals(server.listeningPort, infoJson.getInt("port"))

        // Browser API stays protected while LAN info is public.
        assertEquals(403, resp(base, "GET", "/api/files").code)

        // Protocol mismatch is rejected before showing anything to the user.
        val badProto = prepareJson(listOf(Triple("f1", "a.txt", 1L)), senderInfo.put("protocol", 99))
        val badProtoResp = prepare(base, badProto)
        assertEquals(400, badProtoResp.code)
        assertEquals(LAN_PROTOCOL, badProtoResp.json().getInt("protocol"))

        // Invalid file ids are rejected.
        assertEquals(400, prepare(base, prepareJson(listOf(Triple("../x", "a.txt", 1L)))).code)
        assertTrue(incoming.pendingRequests.value.isEmpty())

        val bytes1 = "hello from the app".toByteArray()
        val bytes2 = ByteArray(70_000) { (it % 251).toByte() }
        val future = prepareAsync(
            base,
            prepareJson(
                listOf(
                    Triple("f1", "../evil.txt", bytes1.size.toLong()),
                    Triple("f2", "b.bin", bytes2.size.toLong()),
                ),
            ),
        )

        val request = waitForPending(incoming)
        assertEquals("Sender Phone", request.sender.alias)
        assertEquals("127.0.0.1", request.sender.ip)
        assertEquals(5511, request.sender.port)
        assertEquals(2, request.files.size)
        assertEquals("evil.txt", request.files[0].fileName)
        assertEquals(bytes1.size.toLong(), request.files[0].size)
        assertEquals("b.bin", request.files[1].fileName)

        // Sender is still blocked while waiting for the receiver's answer.
        assertFalse(future.isDone)
        assertTrue(incoming.accept(request.id))
        val prep = future.get(5, TimeUnit.SECONDS)
        assertEquals(200, prep.code)
        val prepJson = prep.json()
        val sessionId = prepJson.getString("sessionId")
        val tokens = prepJson.getJSONObject("tokens")
        val tok1 = tokens.getString("f1")
        val tok2 = tokens.getString("f2")
        assertTrue(tok1.isNotBlank() && tok2.isNotBlank() && tok1 != tok2)
        assertTrue("pending list clears after accept", incoming.pendingRequests.value.isEmpty())

        // Wrong token or wrong file id is refused.
        val tiny = "no".toByteArray()
        assertEquals(403, upload(base, sessionId, "f1", "not-the-token", tiny).code)
        assertEquals(403, upload(base, sessionId, "f2", tok1, tiny).code)
        assertEquals(403, upload(base, "nosuchsess", "f1", tok1, tiny).code)
        assertTrue(store.receivedFiles().isEmpty())

        // Correct uploads land in the receive folder.
        val up1 = upload(base, sessionId, "f1", tok1, bytes1, "text/plain")
        assertEquals(200, up1.code)
        assertTrue(up1.json().getBoolean("ok"))
        assertEquals("evil.txt", up1.json().getString("name"))
        assertArrayEquals(bytes1, File(store.receivedDir, "evil.txt").readBytes())

        // A token is single-use.
        assertEquals(403, upload(base, sessionId, "f1", tok1, tiny).code)

        val up2 = upload(base, sessionId, "f2", tok2, bytes2)
        assertEquals(200, up2.code)
        assertEquals("b.bin", up2.json().getString("name"))
        assertArrayEquals(bytes2, File(store.receivedDir, "b.bin").readBytes())

        // Live receive progress for the Receive tab: finished, both files, full byte count.
        val receive = incoming.activeReceives.value.single { it.sessionId == sessionId }
        assertTrue(receive.done)
        assertFalse(receive.failed)
        assertEquals("Sender Phone", receive.sender.alias)
        assertEquals(2, receive.filesTotal)
        assertEquals(2, receive.filesDone)
        assertEquals(bytes1.size + bytes2.size.toLong(), receive.bytesReceived)
        assertEquals(listOf("evil.txt", "b.bin"), receive.saved)
        assertEquals(1f, receive.fraction)
        incoming.dismissProgress(sessionId)
        assertTrue(incoming.activeReceives.value.none { it.sessionId == sessionId })

        assertEquals(listOf("evil.txt", "b.bin"), uploaded.map { it.name })
        val activity = server.auth.state.value.activity
        assertTrue(activity.any { it.kind == "upload" && it.text.contains("evil.txt") && it.text.contains("via UserSend app") })
        assertTrue(activity.any { it.text.contains("Sender Phone") })

        // A second transfer with the same filename gets a collision-safe name.
        incoming.clearTrusted() // this sender is now remembered; test the prompt path again
        val autoFuture = prepareAsync(
            base,
            prepareJson(listOf(Triple("f1", "evil.txt", 3L)), senderInfo),
        )
        val second = waitForPending(incoming)
        incoming.accept(second.id)
        val prep2 = autoFuture.get(5, TimeUnit.SECONDS).json()
        val up3 = upload(base, prep2.getString("sessionId"), "f1", prep2.getJSONObject("tokens").getString("f1"), "abc".toByteArray())
        assertEquals(200, up3.code)
        assertEquals("evil_1.txt", up3.json().getString("name"))
        assertTrue(File(store.receivedDir, "evil_1.txt").isFile)

        // A session is gone after its last file; size mismatches are rejected.
        incoming.clearTrusted()
        val prep3 = prepareAsync(base, prepareJson(listOf(Triple("f1", "small.bin", 5L))))
        val third = waitForPending(incoming)
        incoming.accept(third.id)
        val prep3Json = prep3.get(5, TimeUnit.SECONDS).json()
        val mismatch = upload(
            base,
            prep3Json.getString("sessionId"),
            "f1",
            prep3Json.getJSONObject("tokens").getString("f1"),
            "tiny".toByteArray(),
        )
        assertEquals(400, mismatch.code)
        assertFalse(File(store.receivedDir, "small.bin").exists())
        val failedReceive = incoming.activeReceives.value
            .single { it.sessionId == prep3Json.getString("sessionId") }
        assertTrue(failedReceive.done)
        assertTrue(failedReceive.failed)
        assertEquals(0, failedReceive.filesDone)
    }

    @Test
    fun prepareDeclinedTimesOutAndAutoAccepts() {
        val incoming = IncomingTransfers()
        val autoAccept = AtomicBoolean(false)
        val server = startServer(
            incoming = incoming,
            autoAccept = { autoAccept.get() },
        )
        val base = "http://127.0.0.1:${server.listeningPort}"

        // 1. Declined: sender gets 403 declined=true and nothing is saved.
        val declinedFuture = prepareAsync(base, prepareJson(listOf(Triple("f1", "no.txt", 3L))))
        val req = waitForPending(incoming)
        assertTrue(incoming.decline(req.id))
        val declined = declinedFuture.get(5, TimeUnit.SECONDS)
        assertEquals(403, declined.code)
        assertTrue(declined.json().getBoolean("declined"))
        assertEquals("Transfer declined", declined.json().getString("error"))
        assertTrue(incoming.pendingRequests.value.isEmpty())
        assertTrue(store.receivedFiles().isEmpty())

        // 2. Auto-accepted (Quick Save / favourite): returns immediately with no prompt.
        autoAccept.set(true)
        val auto = prepare(base, prepareJson(listOf(Triple("f1", "quick.txt", 5L))))
        assertEquals(200, auto.code)
        val autoJson = auto.json()
        assertTrue(autoJson.getString("sessionId").isNotBlank())
        assertTrue(incoming.pendingRequests.value.isEmpty())
        val up = upload(base, autoJson.getString("sessionId"), "f1", autoJson.getJSONObject("tokens").getString("f1"), "12345".toByteArray())
        assertEquals(200, up.code)
        assertEquals("quick.txt", up.json().getString("name"))

        // 3. Timeout + single-use tokens + TTL expiry on the manager itself.
        var now = 1_000_000L
        val manager = IncomingTransfers(clock = { now })
        val request = IncomingRequest(
            id = "req1",
            sender = LanPeerInfo("A", ip = "192.168.1.20", port = 5511),
            files = listOf(LanFileMeta("f1", "a.txt", 1, "text/plain")),
            receivedAt = now,
        )
        assertEquals(LanApproval.TimedOut, manager.requestApproval(request, timeoutMs = 30))
        assertTrue(manager.pendingRequests.value.isEmpty())
        val (sid, tokens) = manager.openSession(request)
        assertNotNull(manager.authorizeUpload(sid, "f1", tokens.getValue("f1")))
        assertNull("token is single-use", manager.authorizeUpload(sid, "f1", tokens.getValue("f1")))
        val (sid2, tokens2) = manager.openSession(request)
        now += IncomingTransfers.SESSION_TTL_MS + 1
        assertNull("session expires", manager.authorizeUpload(sid2, "f1", tokens2.getValue("f1")))
    }

    @Test
    fun autoAcceptPolicyMatchesQuickSaveAndFavourites() {
        val sender = LanPeerInfo("Fav Phone", ip = "192.168.1.7", port = 5511, fingerprint = "fp")

        assertTrue(shouldAutoAcceptLan(AppSettings(quickSave = true), sender))
        assertFalse(shouldAutoAcceptLan(AppSettings(quickSave = false, quickSaveFavourites = false), sender))

        val fav = AppSettings(
            quickSave = false,
            quickSaveFavourites = true,
            favourites = setOf("http://192.168.1.7:5511/"),
        )
        assertTrue(shouldAutoAcceptLan(fav, sender))
        assertFalse(shouldAutoAcceptLan(fav, sender.copy(ip = "192.168.1.8")))
        assertFalse(shouldAutoAcceptLan(fav, sender.copy(port = 5512)))
        // Favourites stored without a trailing slash still match the sender's address.
        assertTrue(
            shouldAutoAcceptLan(
                fav.copy(favourites = setOf("http://192.168.1.7:5511")),
                sender,
            ),
        )
        assertTrue(shouldAutoAcceptLan(AppSettings(quickSave = true), sender.copy(alias = "Any")))
    }

    @Test
    fun hostsEndpointListsThisHostAndNearbyUserSendHosts() {
        lateinit var srv: UserSendServer
        srv = startServer(
            pairingRequired = false,
            hosts = {
                listOf(
                    // Same device announced twice (two interfaces / re-resolve).
                    LanHost("Kitchen Tablet", "10.0.0.5", 5511, "Galaxy Tab", "0.4.0-beta", "tabletfp"),
                    LanHost("Kitchen Tablet", "192.168.1.9", 5511, "Galaxy Tab", "0.4.0-beta", "tabletfp"),
                    // Our own device re-announced under another address.
                    LanHost("Own duplicate", "10.1.2.3", 9999, "Pixel 9", "0.4.0-beta", "receiverfp123456"),
                    LanHost("Other phone", "10.0.0.6", 5511, "Pixel 7", "0.4.0-beta", "phonefp"),
                )
            },
        )
        val base = "http://127.0.0.1:${srv.listeningPort}"
        // With Require PIN off, /api/hosts works with the open session.
        val r = resp(base, "GET", "/api/hosts")
        assertEquals(200, r.code)
        val items = r.json().getJSONArray("items")
        val objs = (0 until items.length()).map { items.getJSONObject(it) }
        val aliases = objs.map { it.getString("alias") }
        assertTrue("own host is listed", aliases.contains("Lan-Test"))
        assertTrue("nearby UserSend host is listed", aliases.contains("Kitchen Tablet"))
        assertFalse("own host is not listed twice", aliases.contains("Own duplicate"))
        val own = objs.first { it.getString("alias") == "Lan-Test" }
        assertTrue(own.getBoolean("current"))
        assertEquals("Pixel 9", own.getString("deviceModel"))
        assertEquals("0.4.0-beta", own.getString("version"))
        val other = objs.first { it.getString("alias") == "Kitchen Tablet" }
        assertFalse(other.getBoolean("current"))
        assertEquals("10.0.0.5", other.getString("host"))
        assertEquals(5511, other.getInt("port"))
        assertEquals("Galaxy Tab", other.getString("deviceModel"))
        assertEquals("0.4.0-beta", other.getString("version"))
        assertEquals("own host + 2 deduped nearby hosts", 3, objs.size)
        assertTrue(objs.any { it.getString("alias") == "Other phone" })
        assertEquals(1, objs.count { it.getString("alias") == "Kitchen Tablet" })
    }

    @Test
    fun acceptedSenderSkipsTheNextPromptAndOthersStillAsk() {
        val incoming = IncomingTransfers()
        val server = startServer(incoming = incoming)
        val base = "http://127.0.0.1:${server.listeningPort}"

        // First transfer: prompt → accept → upload succeeds.
        val first = prepareAsync(base, prepareJson(listOf(Triple("f1", "first.txt", 5L))))
        val request = waitForPending(incoming)
        assertTrue(incoming.accept(request.id))
        val prep = first.get(5, TimeUnit.SECONDS).json()
        val sessionId = prep.getString("sessionId")
        val token = prep.getJSONObject("tokens").getString("f1")
        assertEquals(200, upload(base, sessionId, "f1", token, "hello".toByteArray()).code)
        assertTrue(File(store.receivedDir, "first.txt").isFile)

        // Second transfer from the same sender: no prompt, immediately accepted.
        val second = prepare(base, prepareJson(listOf(Triple("f1", "second.txt", 2L))))
        assertEquals(200, second.code)
        assertTrue("no prompt for a remembered sender", incoming.pendingRequests.value.isEmpty())
        assertTrue(incoming.isTrusted(LanPeerInfo("Sender Phone", fingerprint = "senderfp12345678")))

        // A different sender (new fingerprint) still needs the user's answer.
        val other = prepareJson(
            listOf(Triple("f1", "third.txt", 1L)),
            senderInfo.put("fingerprint", "anotherfp98765432"),
        )
        val third = prepareAsync(base, other)
        val otherRequest = waitForPending(incoming)
        assertEquals("anotherfp98765432", otherRequest.sender.fingerprint)
        incoming.decline(otherRequest.id)
        assertEquals(403, third.get(5, TimeUnit.SECONDS).code)
        assertEquals(1, incoming.clearTrusted())
        assertFalse(incoming.isTrusted(LanPeerInfo("Sender Phone", fingerprint = "senderfp12345678")))
    }

    @Test
    fun lanSenderSendsTextLocalAndUnknownSizeFilesDirectly() {
        val uploaded = ArrayList<String>()
        val incoming = IncomingTransfers()
        val server = startServer(
            incoming = incoming,
            autoAccept = { true },
            onUploaded = { files -> files.forEach { uploaded += it.name } },
        )
        val port = server.listeningPort
        val target = LanTarget(alias = "Lan-Test", host = "127.0.0.1", port = port)

        val text = store.addText("hello from sender")
        val localFile = File(app.cacheDir, "data.bin").apply {
            writeBytes(ByteArray(150_000) { (it % 251).toByte() })
        }
        val local = store.addLocalFile(localFile, "data.bin", "application/octet-stream")
        val rawFile = File(app.cacheDir, "unknown.txt").apply { writeText("spooled unknown-size file") }
        val unknown = SharedItem(
            id = "unknown-1",
            name = "unknown.txt",
            size = -1,
            uri = Uri.fromFile(rawFile).toString(),
            mime = "text/plain",
            addedAt = 0,
        )

        val progress = ArrayList<Triple<Long, Long, Int>>()
        val perFile = ArrayList<Triple<Int, Long, Long>>() // index, sent, size
        val me = LanIdentity("Sender App", "Pixel 9", "senderfp12345678", "0.4.0-beta", 0)
        val result = LanSender.send(
            target = target,
            items = listOf(text, local, unknown),
            store = store,
            me = me,
            onProgress = { sent, total, done, _ -> progress += Triple(sent, total, done) },
            onFileProgress = { index, _, sent, size -> perFile += Triple(index, sent, size) },
        )
        assertTrue("expected success but was $result", result is LanSendResult.Sent)
        val sent = result as LanSendResult.Sent
        assertEquals(3, sent.count)
        val expectedTotal = text.size + local.size + rawFile.length()
        assertEquals(expectedTotal, sent.totalBytes)
        assertTrue(progress.isNotEmpty())
        assertEquals(expectedTotal, progress.last().first)
        assertEquals(expectedTotal, progress.last().second)
        assertEquals(3, progress.last().third)

        // Every file reports its final byte count (per-file progress for the dialog).
        for (index in 0..2) {
            val last = perFile.last { it.first == index }
            assertEquals("file $index finished", last.third, last.second)
        }

        assertEquals(setOf("data.bin", "unknown.txt", text.name), uploaded.toSet())
        assertArrayEquals(localFile.readBytes(), File(store.receivedDir, "data.bin").readBytes())
        assertEquals("spooled unknown-size file", File(store.receivedDir, "unknown.txt").readText())
        assertEquals("hello from sender", File(store.receivedDir, text.name).readText())
        // Temp spool file is cleaned up.
        assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("lan-send-") })

        // Receiver declines: sender gets Declined and nothing new is saved.
        val declining = IncomingTransfers()
        val declineServer = startServer(incoming = declining, autoAccept = { false })
        val before = store.receivedFiles().size
        val decliner = thread {
            val req = waitForPending(declining)
            declining.decline(req.id)
        }
        val declinedResult = LanSender.send(
            target = LanTarget(alias = "Lan-Test", host = "127.0.0.1", port = declineServer.listeningPort),
            items = listOf(text),
            store = store,
            me = me,
        )
        decliner.join(5000)
        assertTrue("expected declined but was $declinedResult", declinedResult is LanSendResult.Declined)
        assertEquals("Lan-Test", (declinedResult as LanSendResult.Declined).by)
        assertEquals(before, store.receivedFiles().size)
        assertTrue(declining.pendingRequests.value.isEmpty())
    }

    @Test
    fun incomingManagerSurvivesConcurrentDuplicateRequestIds() {
        val incoming = IncomingTransfers()
        val server = startServer(incoming = incoming)
        val base = "http://127.0.0.1:${server.listeningPort}"
        val f1 = prepareAsync(base, prepareJson(listOf(Triple("f1", "one.txt", 1L))))
        val r1 = waitForPending(incoming)
        incoming.accept(r1.id)
        incoming.clearTrusted() // keep this test on the explicit-prompt path
        // Second request can arrive while the first was accepted.
        val f2 = prepareAsync(base, prepareJson(listOf(Triple("f1", "two.txt", 1L))))
        val end = System.currentTimeMillis() + 5000
        var r2: IncomingRequest? = null
        while (System.currentTimeMillis() < end && r2 == null) {
            r2 = incoming.pendingRequests.value.firstOrNull {
                it.id != r1.id && it.files.firstOrNull()?.fileName == "two.txt"
            }
            if (r2 == null) Thread.sleep(10)
        }
        assertNotNull("second prepare request becomes pending", r2)
        val req2 = r2!!
        assertTrue(r1.id != req2.id)
        assertTrue(incoming.accept(req2.id))
        assertNotNull(f1.get(5, TimeUnit.SECONDS).json().getString("sessionId"))
        assertNotNull(f2.get(5, TimeUnit.SECONDS).json().getString("sessionId"))
        assertTrue(incoming.pendingRequests.value.isEmpty())
    }
}
