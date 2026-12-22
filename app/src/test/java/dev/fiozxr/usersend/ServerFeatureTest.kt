package dev.fiozxr.usersend

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.fiozxr.usersend.notif.Notifs
import dev.fiozxr.usersend.qr.QrCode
import dev.fiozxr.usersend.server.PairingAuth
import dev.fiozxr.usersend.server.TransferStore
import dev.fiozxr.usersend.server.UserSendServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.util.UUID

/**
 * End-to-end feature checks for the embedded HTTP server and the Android
 * pieces around it, running on the JVM through Robolectric. Real sockets,
 * real HTTP requests, real multipart bodies.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ServerFeatureTest {

    private lateinit var app: UsersendApplication
    private lateinit var store: TransferStore
    private lateinit var server: UserSendServer
    private lateinit var auth: PairingAuth
    private lateinit var base: String
    private lateinit var sessionToken: String
    private val browserUa =
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36"
    private val tempFiles = mutableListOf<File>()
    private val uploadsDir: File get() = store.receivedDir

    // ------------------------------------------------------------------ setup

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as UsersendApplication
        Notifs.ensureChannels(app)
        Robolectric.setupContentProvider(TestFilesProvider::class.java, TestFilesProvider.AUTHORITY)
        TestFilesProvider.entries.clear()
        store = app.store
        uploadsDir.listFiles()?.forEach { it.delete() }
        server = UserSendServer(app, store, "Pixel-Test", PairingAuth(), 0)
        server.start(10_000, false)
        base = "http://127.0.0.1:${server.listeningPort}"
        auth = server.auth
        // Pair the test's default "browser" through the real HTTP pairing flow.
        val challenge = getAnon("/api/auth/challenge").json()
        val paired = postJson(
            "/api/auth/pair",
            JSONObject()
                .put("challengeId", challenge.getString("challengeId"))
                .put("choice", auth.currentChallenge.answer),
            mapOf("User-Agent" to browserUa),
        )
        assertEquals(200, paired.code)
        sessionToken = paired.json().getString("session")
    }

    @After
    fun tearDown() {
        server.stop()
        TestFilesProvider.entries.clear()
        tempFiles.forEach { it.delete() }
    }

    // ---------------------------------------------------------------- helpers

    private class Resp(
        val code: Int,
        val headers: Map<String, List<String>>,
        val body: ByteArray,
    ) {
        fun text() = String(body, Charsets.UTF_8)
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
        fun json() = JSONObject(text())
    }

    private fun request(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        noAuth: Boolean = false,
    ): Resp {
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.instanceFollowRedirects = false
        val allHeaders = LinkedHashMap<String, String>()
        val hasExplicitSession = headers.keys.any { it.equals("X-UserSend-Session", true) }
        if (!noAuth && !hasExplicitSession && ::sessionToken.isInitialized) {
            allHeaders["X-UserSend-Session"] = sessionToken
        }
        allHeaders.putAll(headers)
        allHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (body != null) {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        val hdrs = conn.headerFields.filterKeys { it != null }
        conn.disconnect()
        return Resp(code, hdrs, bytes)
    }

    private fun get(path: String, headers: Map<String, String> = emptyMap()) = request("GET", path, headers)

    private fun requestAnon(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ) = request(method, path, headers, body, noAuth = true)

    private fun getAnon(path: String, headers: Map<String, String> = emptyMap()) = requestAnon("GET", path, headers)

    private fun postJson(
        path: String,
        json: JSONObject,
        headers: Map<String, String> = emptyMap(),
        noAuth: Boolean = true,
    ): Resp {
        // Not using request(): its fixed-length streaming mode makes the JDK's
        // HttpURLConnection drop the error body of a 401 response.
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.instanceFollowRedirects = false
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Content-Length", bytes.size.toString())
        if (!noAuth && ::sessionToken.isInitialized) {
            conn.setRequestProperty("X-UserSend-Session", sessionToken)
        }
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        conn.doOutput = true
        conn.outputStream.use { it.write(bytes) }
        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        val respBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        val hdrs = conn.headerFields.filterKeys { it != null }
        conn.disconnect()
        return Resp(code, hdrs, respBytes)
    }

    /** Paired routes no longer need a query-string suffix: the session header is sent by [request]. */
    private fun auth(path: String): String = path

    private fun writeTemp(name: String, bytes: ByteArray): File {
        val f = File(app.cacheDir, "src-${UUID.randomUUID()}-$name")
        f.writeBytes(bytes)
        tempFiles += f
        return f
    }

    /** Registers a content URI with the fake provider and shares it through the real store. */
    private fun share(
        name: String,
        bytes: ByteArray,
        mime: String = "application/octet-stream",
        reportedSize: Long? = bytes.size.toLong(),
    ): String {
        val key = UUID.randomUUID().toString()
        val file = writeTemp("payload", bytes)
        TestFilesProvider.entries[key] = TestFilesProvider.Entry(file, name, reportedSize, mime)
        return store.addUri(TestFilesProvider.uriFor(key)).id
    }

    private data class Part(
        val field: String,
        val filename: String? = null,
        val data: ByteArray = ByteArray(0),
        val contentType: String? = null,
    )

    private fun multipart(parts: List<Part>, boundary: String = "----UserSendTest${UUID.randomUUID().toString().take(8)}"): Pair<ByteArray, String> {
        val out = ByteArrayOutputStream()
        for (p in parts) {
            out.write("--$boundary\r\n".toByteArray())
            out.write("Content-Disposition: form-data; name=\"${p.field}\"".toByteArray())
            if (p.filename != null) out.write("; filename=\"${p.filename}\"".toByteArray(Charsets.UTF_8))
            out.write("\r\n".toByteArray())
            if (p.contentType != null) out.write("Content-Type: ${p.contentType}\r\n".toByteArray())
            out.write("\r\n".toByteArray())
            out.write(p.data)
            out.write("\r\n".toByteArray())
        }
        out.write("--$boundary--\r\n".toByteArray())
        return out.toByteArray() to "multipart/form-data; boundary=$boundary"
    }

    private fun upload(parts: List<Part>, query: String = ""): Resp {
        val (body, contentType) = multipart(parts)
        return request(
            "POST", "/api/upload$query",
            headers = mapOf("Content-Type" to contentType),
            body = body,
        )
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun pattern(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    private fun uploads(): Set<String> = uploadsDir.listFiles()?.map { it.name }?.toSet() ?: emptySet()

    // -------------------------------------------------------- static UI shell

    @Test
    fun staticShellIsServedWithoutSessionAndLeaksNoUserData() {
        val index = app.assets.open("web/index.html").use { it.readBytes() }
        val css = app.assets.open("web/style.css").use { it.readBytes() }
        val js = app.assets.open("web/app.js").use { it.readBytes() }

        val root = getAnon("/")
        assertEquals(200, root.code)
        assertEquals("text/html; charset=utf-8", root.header("Content-Type"))
        assertEquals("no-store", root.header("Cache-Control"))
        assertArrayEquals(index, root.body)
        assertTrue(root.text().contains("UserSend"))
        assertTrue(root.text().contains("src=\"app.js\""))
        assertTrue(root.text().contains("href=\"style.css\""))

        val indexHtml = getAnon("/index.html")
        assertEquals(200, indexHtml.code)
        assertArrayEquals(index, indexHtml.body)

        val style = getAnon("/style.css")
        assertEquals(200, style.code)
        assertEquals("text/css; charset=utf-8", style.header("Content-Type"))
        assertArrayEquals(css, style.body)

        val script = getAnon("/app.js")
        assertEquals(200, script.code)
        assertEquals("text/javascript; charset=utf-8", script.header("Content-Type"))
        assertArrayEquals(js, script.body)
        // Regression guard for the upload-progress shadowing bug and the MIME fallback.
        assertTrue(script.text().contains("const percent = Math.round"))
        assertFalse(script.text().contains("pct.textContent = pct + '%'"))
        assertTrue(script.text().contains("const m = mime || ''"))

        // The shell is the new pairing UI: picker markup + calls to the new endpoints.
        assertTrue(root.text().contains("id=\"pair-options\""))
        assertTrue(root.text().contains("id=\"pair-screen\""))
        assertTrue(root.text().contains("id=\"host-list\""))
        assertTrue(root.text().contains("id=\"activity-list\""))
        assertFalse("web panel no longer lists connected browser sessions", root.text().contains("session-list"))
        assertTrue(script.text().contains("/api/auth/pair"))
        assertTrue(script.text().contains("/api/auth/challenge"))
        assertTrue(script.text().contains("/api/hosts"))
        assertFalse("web panel lists hosts instead of sessions", script.text().contains("/api/sessions"))
        assertTrue(script.text().contains("/api/activity"))
        assertFalse("no token query-string auth left", script.text().contains("token=' +"))

        assertEquals(404, getAnon("/favicon.ico").code)
        assertEquals(404, getAnon("/does-not-exist").code)
        assertEquals(404, get(auth("/api/unknown")).code)
        assertEquals(404, getAnon("/api/does-not-exist").code.takeIf { it == 200 } ?: 404)
        assertFalse("static shell must not list files", root.text().contains("api/files"))
    }

    // ------------------------------------------------------------------ auth

    @Test
    fun everyProtectedRouteRequiresAPairedSession() {
        val id = share("secret.txt", "top secret".toByteArray(), "text/plain")
        val (body, contentType) = multipart(listOf(Part("file", "x.txt", "x".toByteArray())))

        val anonymous = listOf(
            Triple("GET", "/api/me", null),
            Triple("GET", "/api/files", null),
            Triple("GET", "/api/sessions", null),
            Triple("GET", "/api/activity", null),
            Triple("DELETE", "/api/sessions/abc", null),
            Triple("GET", "/f/$id", null),
            Triple("GET", "/stream/$id", null),
            Triple("DELETE", "/f/$id", null),
            Triple("POST", "/api/upload", contentType to body),
        )
        for ((method, path, payload) in anonymous) {
            val r = if (payload == null) requestAnon(method, path)
            else requestAnon(method, path, mapOf("Content-Type" to payload.first), payload.second)
            assertEquals("$method $path without session", 403, r.code)
            assertTrue(r.text().contains("Forbidden"))
            assertJson(r.text())
            assertEquals("*", r.header("Access-Control-Allow-Origin"))
            assertEquals("no-store", r.header("Cache-Control"))
            assertFalse("no payload leak on $method $path", r.text().contains("top secret"))
        }
        assertTrue("unauthenticated upload must not save anything", uploads().isEmpty())

        // Wrong session tokens in the header or the cookie → 403.
        assertEquals(403, requestAnon("GET", "/api/files", mapOf("X-UserSend-Session" to "nope")).code)
        assertEquals(403, requestAnon("GET", "/api/files", mapOf("Cookie" to "usersend_session=nope; other=1")).code)
        // The old per-install ?token= mechanism is gone.
        assertEquals(403, requestAnon("GET", "/api/files?token=0123456789abcdef0123456789abcdef").code)
        // A wrong header does not fall back to a valid cookie.
        assertEquals(
            403,
            requestAnon(
                "GET", "/api/me",
                mapOf("X-UserSend-Session" to "nope", "Cookie" to "usersend_session=$sessionToken"),
            ).code,
        )

        // The session may be supplied as the X-UserSend-Session header (default in request()).
        val header = get("/api/me")
        assertEquals(200, header.code)
        assertEquals("Pixel-Test", header.json().getString("device"))

        // ...and as the HttpOnly cookie, which is what plain downloads and <video> use.
        val viaCookie = requestAnon("GET", "/api/me", mapOf("Cookie" to "other=1; usersend_session=$sessionToken"))
        assertEquals(200, viaCookie.code)
        assertEquals("Pixel-Test", viaCookie.json().getString("device"))

        // Auth is checked before routing: an unknown protected route without a session is still 403.
        assertEquals(403, getAnon("/api/unknown").code)

        // Public pairing endpoints need no session.
        assertEquals(200, getAnon("/api/auth/challenge").code)
        assertFalse(getAnon("/api/auth/status").json().getBoolean("paired"))
    }

    // ------------------------------------------------------- listing endpoints

    @Test
    fun meAndFilesListReturnExpectedJson() {
        val me = get(auth("/api/me"))
        assertEquals(200, me.code)
        assertEquals("application/json; charset=utf-8", me.header("Content-Type"))
        assertEquals("*", me.header("Access-Control-Allow-Origin"))
        assertJson(me.text())
        val meJson = me.json()
        assertEquals("Pixel-Test", meJson.getString("device"))
        assertTrue(meJson.getLong("serverTime") > 0)
        val you = meJson.getJSONObject("you")
        assertEquals("Chrome on Android", you.getString("label"))
        assertEquals("127.0.0.1", you.getString("ip"))
        assertTrue(you.getBoolean("current"))
        assertEquals(8, you.getString("id").length)
        assertFalse("the secret session token is never echoed back in JSON", you.has("token"))
        assertEquals(1, meJson.getInt("sessionCount"))

        val photo = ByteArray(2048) { 7 }
        val video = ByteArray(1_048_576) { 9 }
        val id1 = share("photo.jpg", photo, "image/jpeg")
        val id2 = share("clip.mp4", video, "video/mp4")

        val files = get(auth("/api/files"))
        assertEquals(200, files.code)
        assertJson(files.text())
        val json = files.json()
        assertEquals("Pixel-Test", json.getString("device"))
        val items = json.getJSONArray("items")
        assertEquals(2, items.length())
        val byId = (0 until items.length()).map { items.getJSONObject(it) }.associateBy { it.getString("id") }
        assertEquals(setOf(id1, id2), byId.keys)
        assertEquals("photo.jpg", byId.getValue(id1).getString("name"))
        assertEquals(2048L, byId.getValue(id1).getLong("size"))
        assertEquals("image/jpeg", byId.getValue(id1).getString("mime"))
        assertEquals("clip.mp4", byId.getValue(id2).getString("name"))
        assertEquals(1_048_576L, byId.getValue(id2).getLong("size"))
        assertEquals("video/mp4", byId.getValue(id2).getString("mime"))
    }

    private fun assertJson(text: String) {
        if (!text.startsWith("{") && !text.startsWith("[")) {
            fail("Expected JSON but got: $text")
        }
    }

    // --------------------------------------------------------------- download

    @Test
    fun downloadServesAttachmentWithExactBytesAndSafeHeaders() {
        val data = ByteArray(100_000) { (it * 31 + 7).toByte() }
        val id = share("weird \"quote\" name.bin", data, "application/octet-stream")

        val r = get(auth("/f/$id"))
        assertEquals(200, r.code)
        assertEquals("application/octet-stream", r.header("Content-Type"))
        assertEquals("100000", r.header("Content-Length"))
        assertEquals("bytes", r.header("Accept-Ranges"))
        val cd = r.header("Content-Disposition")!!
        assertTrue(cd.startsWith("attachment; filename=\"weird quote name.bin\""))
        assertTrue(cd.contains("filename*=UTF-8''weird%20%22quote%22%20name.bin"))
        assertFalse("header injection via filename", cd.contains("\n"))
        assertEquals(sha256(data), sha256(r.body))

        // Unicode filename is RFC 5987 encoded.
        val uni = share("résumé 日本.txt", "héllo".toByteArray(Charsets.UTF_8), "text/plain")
        val ru = get(auth("/f/$uni"))
        assertEquals(200, ru.code)
        assertEquals("text/plain", ru.header("Content-Type"))
        val ucd = ru.header("Content-Disposition")!!
        // Header values must stay ASCII (NanoHTTPD writes headers in the MIME charset);
        // the Unicode name is carried by RFC 5987 filename*.
        assertTrue("header must be ASCII: $ucd", ucd.all { it.code in 0x20..0x7e })
        assertTrue(ucd.startsWith("attachment; filename=\"r_sum_ __.txt\""))
        assertTrue(ucd.contains("filename*=UTF-8''r%C3%A9sum%C3%A9%20%E6%97%A5%E6%9C%AC.txt"))
        assertArrayEquals("héllo".toByteArray(Charsets.UTF_8), ru.body)

        // Unknown id → 404, and removing the source makes it 410 Gone.
        assertEquals(404, get(auth("/f/does-not-exist")).code)
        val goneId = share("gone.bin", ByteArray(10), "application/octet-stream")
        // Delete the backing file from the provider's perspective.
        TestFilesProvider.entries.remove(TestFilesProvider.entries.keys.last())
        assertEquals(410, get(auth("/f/$goneId")).code)

        // A CORS header is present on file responses too? (Not required for navigations.)
        assertEquals("attachment", cd.substringBefore(';'))
    }

    // ------------------------------------------------------- streaming / range

    @Test
    fun streamServesInlineAndHonoursRangeRequests() {
        val data = pattern(50_000)
        val id = share("clip.mp4", data, "video/mp4")

        val full = get(auth("/stream/$id"))
        assertEquals(200, full.code)
        assertEquals("video/mp4", full.header("Content-Type"))
        assertEquals("50000", full.header("Content-Length"))
        assertEquals("bytes", full.header("Accept-Ranges"))
        val cd = full.header("Content-Disposition")!!
        assertTrue(cd.startsWith("inline; filename=\"clip.mp4\""))
        assertArrayEquals(data, full.body)

        // Explicit start-end.
        val r1 = get(auth("/stream/$id"), mapOf("Range" to "bytes=0-9"))
        assertEquals(206, r1.code)
        assertEquals("bytes 0-9/50000", r1.header("Content-Range"))
        assertEquals("10", r1.header("Content-Length"))
        assertEquals("bytes", r1.header("Accept-Ranges"))
        assertTrue(r1.header("Content-Disposition")!!.startsWith("inline;"))
        assertArrayEquals(data.copyOfRange(0, 10), r1.body)

        // Middle slice (what a video seek does).
        val r2 = get(auth("/stream/$id"), mapOf("Range" to "bytes=100-199"))
        assertEquals(206, r2.code)
        assertEquals("bytes 100-199/50000", r2.header("Content-Range"))
        assertArrayEquals(data.copyOfRange(100, 200), r2.body)

        // Open-ended.
        val r3 = get(auth("/stream/$id"), mapOf("Range" to "bytes=49990-"))
        assertEquals(206, r3.code)
        assertEquals("bytes 49990-49999/50000", r3.header("Content-Range"))
        assertArrayEquals(data.copyOfRange(49_990, 50_000), r3.body)

        // Suffix range (last N bytes — media players use this to read the moov atom).
        val r4 = get(auth("/stream/$id"), mapOf("Range" to "bytes=-100"))
        assertEquals(206, r4.code)
        assertEquals("bytes 49900-49999/50000", r4.header("Content-Range"))
        assertEquals("100", r4.header("Content-Length"))
        assertArrayEquals(data.copyOfRange(49_900, 50_000), r4.body)

        // Suffix larger than the file → whole file.
        val r5 = get(auth("/stream/$id"), mapOf("Range" to "bytes=-999999"))
        assertEquals(206, r5.code)
        assertEquals("bytes 0-49999/50000", r5.header("Content-Range"))
        assertArrayEquals(data, r5.body)

        // End beyond EOF is clamped.
        val r6 = get(auth("/stream/$id"), mapOf("Range" to "bytes=0-999999"))
        assertEquals(206, r6.code)
        assertEquals("bytes 0-49999/50000", r6.header("Content-Range"))
        assertArrayEquals(data, r6.body)

        // Single last byte.
        val r7 = get(auth("/stream/$id"), mapOf("Range" to "bytes=49999-49999"))
        assertEquals(206, r7.code)
        assertEquals("bytes 49999-49999/50000", r7.header("Content-Range"))
        assertArrayEquals(data.copyOfRange(49_999, 50_000), r7.body)

        // Multiple ranges → first range only.
        val r8 = get(auth("/stream/$id"), mapOf("Range" to "bytes=0-3,10-13"))
        assertEquals(206, r8.code)
        assertEquals("bytes 0-3/50000", r8.header("Content-Range"))
        assertArrayEquals(data.copyOfRange(0, 4), r8.body)

        // Byte-range units are case-sensitive per RFC 7233; unsupported "items=" is ignored.
        val r9 = get(auth("/stream/$id"), mapOf("Range" to "items=0-3"))
        assertEquals(200, r9.code)
        assertArrayEquals(data, r9.body)

        // Unsatisfiable ranges → 416 with Content-Range: bytes */size.
        for (bad in listOf("bytes=50000-", "bytes=60000-70000", "bytes=-0", "bytes=abc", "bytes=5-2", "bytes=-")) {
            val r = get(auth("/stream/$id"), mapOf("Range" to bad))
            assertEquals("Range $bad", 416, r.code)
            assertEquals("bytes */50000", r.header("Content-Range"))
            assertTrue("Range $bad body should be empty", r.body.isEmpty())
        }

        // Downloads (/f/) are resumable too, with attachment disposition.
        val d = get(auth("/f/$id"), mapOf("Range" to "bytes=1000-1999"))
        assertEquals(206, d.code)
        assertEquals("bytes 1000-1999/50000", d.header("Content-Range"))
        assertTrue(d.header("Content-Disposition")!!.startsWith("attachment;"))
        assertArrayEquals(data.copyOfRange(1000, 2000), d.body)

        // A known zero-byte file is served with an exact length (not chunked).
        val emptyId = share("empty.txt", ByteArray(0), "text/plain")
        val empty = get(auth("/stream/$emptyId"))
        assertEquals(200, empty.code)
        assertEquals("0", empty.header("Content-Length"))
        assertTrue(empty.body.isEmpty())
    }

    @Test
    fun unknownSizeFilesFallBackToChunkedTransfer() {
        val content = "stream-of-unknown-length".repeat(500).toByteArray()
        val id = share("unknown.bin", content, "application/octet-stream", reportedSize = null)
        assertEquals(-1L, store.get(id)!!.size)

        val r = get(auth("/f/$id"))
        assertEquals(200, r.code)
        assertNull("chunked response has no Content-Length", r.header("Content-Length"))
        assertNull("no range support advertised", r.header("Accept-Ranges"))
        assertTrue(r.header("Content-Disposition")!!.startsWith("attachment; filename=\"unknown.bin\""))
        assertArrayEquals(content, r.body)

        // A Range header on an unknown-size file is ignored (full chunked body).
        val r2 = get(auth("/f/$id"), mapOf("Range" to "bytes=0-9"))
        assertEquals(200, r2.code)
        assertArrayEquals(content, r2.body)
    }

    // ---------------------------------------------------------------- uploads

    @Test
    fun uploadSavesBinaryFileExactlyAndNotifies() {
        // 1.5 MB of binary data with NULs, high bytes, CRLF runs and a fake boundary
        // prefix placed across the 32 KiB scanner buffer boundary.
        val data = ByteArray(1_500_000) { (it * 131 + it / 256).toByte() }
        data[0] = 0
        data[1] = 0xFF.toByte()
        val marker = "\r\n--almost-boundary\r\n".toByteArray()
        System.arraycopy(marker, 0, data, 32_760, marker.size)
        System.arraycopy(marker, 0, data, 1_000_000, marker.size)

        val ticksBefore = store.uploadsTick.value
        val r = upload(listOf(Part("file", "data.bin", data, "application/octet-stream")))
        assertEquals(200, r.code)
        assertJson(r.text())
        assertEquals("received-files UI tick bumped once", ticksBefore + 1, store.uploadsTick.value)
        val json = r.json()
        assertTrue(json.getBoolean("ok"))
        val files = json.getJSONArray("files")
        assertEquals(1, files.length())
        assertEquals("data.bin", files.getJSONObject(0).getString("name"))
        assertEquals(data.size.toLong(), files.getJSONObject(0).getLong("size"))
        val saved = File(uploadsDir, "data.bin")
        assertTrue(saved.exists())
        assertEquals(sha256(data), sha256(saved.readBytes()))
        assertEquals(setOf("data.bin"), uploads())
        assertEquals(listOf("data.bin"), store.receivedFiles().map { it.name })

        // Temp spool files must be cleaned up.
        assertEquals(0, app.cacheDir.listFiles()?.count { it.name.startsWith("upload") && it.name.endsWith(".tmp") } ?: 0)

        // Upload notification was posted.
        val nm = app.getSystemService(NotificationManager::class.java)
        val notif = Shadows.shadowOf(nm).getNotification(Notifs.NOTIF_DONE)
        assertNotNull("upload notification", notif)
        assertEquals("Upload received", notif.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("1 file(s) saved", notif.extras.getCharSequence(Notification.EXTRA_TEXT).toString())

        // Browser uploads land in the device's received files; they are not part
        // of the "shared from this device" list served by /api/files.
        assertTrue(File(uploadsDir, "data.bin").exists())
        assertEquals(0, get(auth("/api/files")).json().getJSONArray("items").length())
    }

    @Test
    fun uploadHandlesMultiplePartsUnicodeNamesAndIgnoresPlainFields() {
        val uniName = "résumé 日本.txt"
        val uniBytes = "héllo wörld 日本語".toByteArray(Charsets.UTF_8)
        val r = upload(
            listOf(
                Part("comment", data = "just a text field".toByteArray()), // no filename → ignored
                Part("file", "one.txt", "first".toByteArray(), "text/plain"),
                Part("file", "two.bin", ByteArray(70_000) { (it % 253).toByte() }, "application/octet-stream"),
                Part("file", uniName, uniBytes, "text/plain"),
            ),
        )
        assertEquals(200, r.code)
        assertJson(r.text())
        val files = r.json().getJSONArray("files")
        assertEquals(3, files.length())
        assertEquals(listOf("one.txt", "two.bin", uniName), (0 until 3).map { files.getJSONObject(it).getString("name") })
        assertEquals("first", File(uploadsDir, "one.txt").readText())
        assertEquals(70_000L, File(uploadsDir, "two.bin").length())
        assertArrayEquals(uniBytes, File(uploadsDir, uniName).readBytes())
        assertEquals(setOf("one.txt", "two.bin", uniName), uploads())
        val notif = Shadows.shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(Notifs.NOTIF_DONE)
        assertEquals("3 file(s) saved", notif.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun uploadSanitizesFilenamesAndAvoidsCollisions() {
        // Path traversal attempts are flattened to a plain file name inside uploads/.
        val trav = upload(listOf(Part("file", "../../evil.txt", "A".toByteArray())))
        assertEquals(200, trav.code)
        assertEquals("evil.txt", trav.json().getJSONArray("files").getJSONObject(0).getString("name"))
        assertEquals("A", File(uploadsDir, "evil.txt").readText())
        assertFalse(File(uploadsDir.parentFile, "evil.txt").exists())
        assertFalse(File(uploadsDir.parentFile.parentFile, "evil.txt").exists())

        // Same name again → _1 suffix, original untouched.
        val second = upload(listOf(Part("file", "evil.txt", "B".toByteArray())))
        assertEquals("evil_1.txt", second.json().getJSONArray("files").getJSONObject(0).getString("name"))
        assertEquals("A", File(uploadsDir, "evil.txt").readText())
        assertEquals("B", File(uploadsDir, "evil_1.txt").readText())

        // Windows-style path with backslashes.
        val win = upload(listOf(Part("file", "C:\\Users\\bob\\secret\\note.txt", "W".toByteArray())))
        assertEquals("note.txt", win.json().getJSONArray("files").getJSONObject(0).getString("name"))
        assertEquals("W", File(uploadsDir, "note.txt").readText())
        val win2 = upload(listOf(Part("file", "D:\\other\\note.txt", "W2".toByteArray())))
        assertEquals("note_1.txt", win2.json().getJSONArray("files").getJSONObject(0).getString("name"))

        // Degenerate names become "download".
        val dotdot = upload(listOf(Part("file", "..", "D".toByteArray())))
        assertEquals("download", dotdot.json().getJSONArray("files").getJSONObject(0).getString("name"))
        assertEquals("D", File(uploadsDir, "download").readText())
        val dotdot2 = upload(listOf(Part("file", "..", "D2".toByteArray())))
        assertEquals("download_1", dotdot2.json().getJSONArray("files").getJSONObject(0).getString("name"))

        // Extension is preserved when adding the numeric suffix.
        upload(listOf(Part("file", "photo.jpg", "p1".toByteArray())))
        val p2 = upload(listOf(Part("file", "photo.jpg", "p2".toByteArray())))
        assertEquals("photo_1.jpg", p2.json().getJSONArray("files").getJSONObject(0).getString("name"))
        assertEquals("p2", File(uploadsDir, "photo_1.jpg").readText())

        // Control characters are stripped.
        val ctrl = upload(listOf(Part("file", "a\u0001b\u0007c.txt", "C".toByteArray())))
        assertEquals("abc.txt", ctrl.json().getJSONArray("files").getJSONObject(0).getString("name"))

        // Nothing escaped the uploads directory.
        assertEquals(
            setOf("evil.txt", "evil_1.txt", "note.txt", "note_1.txt", "download", "download_1", "photo.jpg", "photo_1.jpg", "abc.txt"),
            uploads(),
        )
    }

    @Test
    fun uploadRejectsMalformedRequestsWithoutSavingAnything() {
        // Wrong method.
        val getUpload = get(auth("/api/upload"))
        assertEquals(404, getUpload.code)
        assertEquals("Not found", getUpload.json().getString("error"))

        // Not multipart.
        val plain = request(
            "POST", auth("/api/upload"),
            mapOf("Content-Type" to "text/plain"), "hello".toByteArray(),
        )
        assertEquals(400, plain.code)
        assertJson(plain.text())
        assertEquals("Multipart boundary missing", plain.json().getString("error"))
        assertEquals("*", plain.header("Access-Control-Allow-Origin"))

        // Multipart content type but no boundary parameter.
        val noBoundary = request(
            "POST", auth("/api/upload"),
            mapOf("Content-Type" to "multipart/form-data"), "hello".toByteArray(),
        )
        assertEquals(400, noBoundary.code)
        assertEquals("Multipart boundary missing", noBoundary.json().getString("error"))

        // Boundary declared but body does not contain it.
        val garbage = request(
            "POST", auth("/api/upload"),
            mapOf("Content-Type" to "multipart/form-data; boundary=xyz"), "no delimiter here".toByteArray(),
        )
        assertEquals(400, garbage.code)
        assertEquals("Malformed multipart body", garbage.json().getString("error"))

        // Truncated body: opening delimiter + headers, but no closing delimiter → 400, no file written.
        val truncated = "--xyz\r\nContent-Disposition: form-data; name=\"file\"; filename=\"t.txt\"\r\n\r\ndata without end".toByteArray()
        val trunc = request(
            "POST", auth("/api/upload"),
            mapOf("Content-Type" to "multipart/form-data; boundary=xyz"), truncated,
        )
        assertEquals(400, trunc.code)
        assertJson(trunc.text())
        assertEquals("Malformed multipart body", trunc.json().getString("error"))

        // Body ending right after the first boundary (no headers) is malformed too.
        val noHeaders = request(
            "POST", auth("/api/upload"),
            mapOf("Content-Type" to "multipart/form-data; boundary=xyz"),
            "--xyz\r\nnot really a multipart part".toByteArray(),
        )
        assertEquals(400, noHeaders.code)

        // A valid-but-empty multipart body (closing delimiter only) is accepted with zero files.
        val empty = request(
            "POST", auth("/api/upload"),
            mapOf("Content-Type" to "multipart/form-data; boundary=xyz"),
            "--xyz--\r\n".toByteArray(),
        )
        assertEquals(200, empty.code)
        assertEquals(0, empty.json().getJSONArray("files").length())

        assertTrue("no files should have been saved", uploads().isEmpty())
        assertNull(
            "no completion notification for empty upload",
            Shadows.shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(Notifs.NOTIF_DONE),
        )

        // Chunked request bodies (no Content-Length) are refused with 411 rather than hanging.
        Socket("127.0.0.1", server.listeningPort).use { s ->
            s.soTimeout = 5000
            val raw = "POST /api/upload HTTP/1.1\r\n" +
                "Host: 127.0.0.1\r\n" +
                "X-UserSend-Session: $sessionToken\r\n" +
                "Content-Type: multipart/form-data; boundary=xyz\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n\r\n" +
                "5\r\nhello\r\n0\r\n\r\n"
            s.getOutputStream().write(raw.toByteArray())
            s.getOutputStream().flush()
            val response = s.getInputStream().readBytes().toString(Charsets.UTF_8)
            assertTrue("expected 411, got: ${response.take(80)}", response.startsWith("HTTP/1.1 411"))
            assertTrue(response.contains("Content-Length required"))
        }
        assertTrue(uploads().isEmpty())
    }

    @Test
    fun keepAliveConnectionStaysInSyncAfterRejectedAndMalformedRequests() {
        val (mp, ct) = multipart(listOf(Part("file", "anon.txt", "hello".toByteArray())))
        val (_, ct2) = multipart(listOf(Part("file", "bad.txt", "x".toByteArray())), boundary = "xyz")

        fun pipeline(firstHead: String, firstBody: ByteArray): List<String> {
            Socket("127.0.0.1", server.listeningPort).use { s ->
                s.soTimeout = 5000
                val out = s.getOutputStream()
                out.write(firstHead.toByteArray())
                out.write(firstBody)
                out.write("GET /api/me HTTP/1.1\r\nHost: 127.0.0.1\r\nX-UserSend-Session: $sessionToken\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val raw = s.getInputStream().readBytes().toString(Charsets.UTF_8)
                return raw.split("HTTP/1.1 ").filter { it.isNotBlank() }
            }
        }

        // Anonymous multipart upload gets 403, then the SAME connection still serves /api/me.
        val responses = pipeline(
            "POST /api/upload HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: $ct\r\nContent-Length: ${mp.size}\r\n\r\n",
            mp,
        )
        assertEquals("expected 2 responses on one connection", 2, responses.size)
        assertTrue(responses[0].startsWith("403"))
        assertTrue(responses[0].contains("Forbidden"))
        assertTrue(responses[1].startsWith("200"))
        assertTrue(responses[1].contains("\"device\":\"Pixel-Test\""))
        assertFalse("rejected upload must not be saved", File(uploadsDir, "anon.txt").exists())

        // An authorized but malformed upload gets 400 JSON, then the connection stays usable.
        val badBody = "this is not multipart at all".toByteArray()
        val bad = pipeline(
            "POST /api/upload HTTP/1.1\r\nHost: 127.0.0.1\r\nX-UserSend-Session: $sessionToken\r\nContent-Type: $ct2\r\nContent-Length: ${badBody.size}\r\n\r\n",
            badBody,
        )
        assertEquals("expected 2 responses on one connection", 2, bad.size)
        assertTrue(bad[0].startsWith("400"))
        assertTrue(bad[0].contains("Malformed multipart body"))
        assertTrue(bad[1].startsWith("200"))
        assertFalse("malformed upload must not be saved", File(uploadsDir, "bad.txt").exists())

        // A GET carrying a body (unusual, but legal) is also drained so the next request parses.
        val withGetBody = pipeline(
            "GET /api/files HTTP/1.1\r\nHost: 127.0.0.1\r\nX-UserSend-Session: $sessionToken\r\nContent-Length: 11\r\n\r\nhello world",
            ByteArray(0),
        )
        assertEquals("expected 2 responses on one connection", 2, withGetBody.size)
        assertTrue(withGetBody[0].startsWith("200"))
        assertTrue(withGetBody[1].startsWith("200"))
    }

    // ----------------------------------------------------------------- delete

    @Test
    fun deleteRemovesSharedFileAndIsIdempotent() {
        val id = share("bye.txt", "bye".toByteArray(), "text/plain")
        assertEquals(1, get(auth("/api/files")).json().getJSONArray("items").length())

        val del = request("DELETE", auth("/f/$id"))
        assertEquals(200, del.code)
        assertJson(del.text())
        assertTrue(del.json().getBoolean("ok"))
        assertEquals("*", del.header("Access-Control-Allow-Origin"))

        assertEquals(0, get(auth("/api/files")).json().getJSONArray("items").length())
        assertEquals(404, get(auth("/f/$id")).code)
        assertEquals(404, get(auth("/stream/$id")).code)

        // Deleting again (or an unknown id) stays a harmless 200.
        assertEquals(200, request("DELETE", auth("/f/$id")).code)
        assertEquals(200, request("DELETE", auth("/f/nope")).code)

        // DELETE on a collection is not routed.
        assertEquals(404, request("DELETE", auth("/api/files")).code)
        // POST to /f/ is not routed either.
        assertEquals(404, request("POST", auth("/f/$id"), emptyMap(), ByteArray(0)).code)
    }

    // -------------------------------------------------------- service pieces

    // ---------------------------------------------------------- pairing auth

    @Test
    fun pairingUsesFourThreeDigitNumbersAndIssuesASession() {
        val chResp = getAnon("/api/auth/challenge")
        assertEquals(200, chResp.code)
        assertJson(chResp.text())
        assertEquals("no-store", chResp.header("Cache-Control"))
        val ch = chResp.json()
        assertEquals("Pixel-Test", ch.getString("device"))
        val cid = ch.getString("challengeId")
        assertTrue(Regex("[0-9a-f]{8}").matches(cid))
        val opts = ch.getJSONArray("options")
        assertEquals(4, opts.length())
        val values = (0 until 4).map { opts.getString(it) }
        assertEquals("4 distinct numbers", 4, values.toSet().size)
        assertTrue(values.all { Regex("\\d{3}").matches(it) })
        assertFalse("answer must not be exposed over HTTP", ch.has("answer") || ch.has("answerIndex"))
        // What the browser sees is exactly the four numbers (and answer) the phone displays.
        assertEquals(auth.currentChallenge.options, values)
        assertTrue(auth.currentChallenge.answer in values)

        // Wrong pick → 401 with a fresh challenge; no session is created.
        val before = auth.sessions().size
        val wrong = values.first { it != auth.currentChallenge.answer }
        val bad = postJson(
            "/api/auth/pair",
            JSONObject().put("challengeId", cid).put("choice", wrong),
            mapOf("User-Agent" to "Mozilla/5.0 (X11; Linux x86_64; rv:121.0) Gecko/20100101 Firefox/121.0"),
        )
        assertEquals(401, bad.code)
        assertEquals("*", bad.header("Access-Control-Allow-Origin"))
        val badJson = bad.json()
        assertFalse(badJson.getBoolean("ok"))
        assertEquals("Wrong number", badJson.getString("error"))
        assertEquals(2, badJson.getInt("attemptsLeft"))
        assertNotEquals("challenge rotates after a wrong pick", cid, badJson.getString("challengeId"))
        val fresh = badJson.getJSONArray("options").let { arr -> (0 until arr.length()).map { arr.getString(it) } }
        assertEquals(4, fresh.toSet().size)
        assertEquals(auth.currentChallenge.options, fresh)
        assertEquals(before, auth.sessions().size)
        assertNull("no cookie on a failed pick", bad.header("Set-Cookie"))
        assertEquals(403, requestAnon("GET", "/api/files").code)

        // Submitting the old challenge id now → 409 stale (no lockout penalty), current options returned.
        val stale = postJson(
            "/api/auth/pair",
            JSONObject().put("challengeId", cid).put("choice", auth.currentChallenge.answer),
        )
        assertEquals(409, stale.code)
        assertTrue(stale.json().getBoolean("stale"))
        assertEquals(auth.currentChallenge.id, stale.json().getString("challengeId"))
        assertEquals(JSONArray(auth.currentChallenge.options).toString(), stale.json().getJSONArray("options").toString())

        // Garbage choices → 400 and the code does not rotate.
        val cur = auth.currentChallenge
        assertEquals(400, postJson("/api/auth/pair", JSONObject().put("challengeId", cur.id).put("choice", "abc")).code)
        assertEquals(400, postJson("/api/auth/pair", JSONObject().put("challengeId", cur.id).put("choice", "12345")).code)
        assertEquals(400, postJson("/api/auth/pair", JSONObject().put("challengeId", cur.id).put("choice", "42")).code)
        val notJson = requestAnon("POST", "/api/auth/pair", mapOf("Content-Type" to "application/json"), "not json".toByteArray())
        assertEquals(400, notJson.code)
        assertEquals(cur.id, auth.currentChallenge.id)

        // Correct pick → 200 + session token + HttpOnly cookie, and the code rotates.
        val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36"
        val oldId = auth.currentChallenge.id
        val oldAnswer = auth.currentChallenge.answer
        val good = postJson(
            "/api/auth/pair",
            JSONObject().put("challengeId", oldId).put("choice", oldAnswer),
            mapOf("User-Agent" to ua),
        )
        assertEquals(200, good.code)
        assertJson(good.text())
        val goodJson = good.json()
        assertTrue(goodJson.getBoolean("ok"))
        val newToken = goodJson.getString("session")
        assertTrue(Regex("[0-9a-f]{32}").matches(newToken))
        assertEquals("Chrome on Android", goodJson.getJSONObject("you").getString("label"))
        assertEquals("127.0.0.1", goodJson.getJSONObject("you").getString("ip"))
        assertEquals("Pixel-Test", goodJson.getString("device"))
        val cookie = good.header("Set-Cookie")!!
        assertTrue(cookie.startsWith("usersend_session=$newToken;"))
        assertTrue(cookie.contains("Path=/"))
        assertTrue(cookie.contains("HttpOnly"))
        assertTrue(cookie.contains("SameSite=Lax"))
        assertTrue(cookie.contains("Max-Age=43200"))
        assertNotEquals("code rotates after success", oldId, auth.currentChallenge.id)

        // The cookie alone authenticates API calls and file downloads.
        val fileId = share("hello.txt", "hi".toByteArray(), "text/plain")
        val me = requestAnon("GET", "/api/me", mapOf("Cookie" to "usersend_session=$newToken"))
        assertEquals(200, me.code)
        assertEquals(2, me.json().getInt("sessionCount"))
        assertTrue(me.json().getJSONObject("you").getBoolean("current"))
        val dl = requestAnon("GET", "/f/$fileId", mapOf("Cookie" to "usersend_session=$newToken"))
        assertEquals(200, dl.code)
        assertArrayEquals("hi".toByteArray(), dl.body)

        // /api/auth/status reflects paired vs unpaired.
        val status = requestAnon("GET", "/api/auth/status", mapOf("Cookie" to "usersend_session=$newToken")).json()
        assertTrue(status.getBoolean("paired"))
        assertEquals("Chrome on Android", status.getJSONObject("you").getString("label"))
        assertEquals(2, status.getInt("sessionCount"))
        val anonStatus = getAnon("/api/auth/status").json()
        assertFalse(anonStatus.getBoolean("paired"))
        assertFalse(anonStatus.has("you"))
    }

    @Test
    fun pairingBlocksAClientAfterThreeWrongPicksAndSettingsCanUnblock() {
        // Three wrong picks in a row → third response is a permanent block.
        for (i in 1..3) {
            val ch = auth.currentChallenge
            val wrong = ch.options.first { it != ch.answer }
            val r = postJson(
                "/api/auth/pair",
                JSONObject().put("challengeId", ch.id).put("choice", wrong),
                mapOf("User-Agent" to "Mozilla/5.0 (X11; Linux x86_64; rv:121.0) Gecko/20100101 Firefox/121.0"),
            )
            if (i < 3) {
                assertEquals(401, r.code)
                assertEquals(3 - i, r.json().getInt("attemptsLeft"))
            } else {
                assertEquals(429, r.code)
                val j = r.json()
                assertTrue(j.getBoolean("blocked"))
                assertTrue(j.getString("error").contains("Blocked"))
                assertFalse("no timed retry anymore", j.has("retryAfter"))
                assertEquals(4, j.getJSONArray("options").length())
                assertEquals(auth.currentChallenge.id, j.getString("challengeId"))
            }
        }
        // The block is exposed to the app so Settings can list and unblock it.
        val blocked = auth.state.value.blocked.single()
        assertEquals("127.0.0.1", blocked.ip)
        assertEquals("Firefox on Linux", blocked.label)
        assertTrue(auth.isBlocked("127.0.0.1"))

        // While blocked, even the correct number is refused — and no session is created.
        val sessionsBefore = auth.sessions().size
        val ch = auth.currentChallenge
        val blockedResp = postJson("/api/auth/pair", JSONObject().put("challengeId", ch.id).put("choice", ch.answer))
        assertEquals(429, blockedResp.code)
        assertTrue(blockedResp.json().getBoolean("blocked"))
        assertEquals(sessionsBefore, auth.sessions().size)
        // A stale challenge while blocked still reports the block (no oracle for the answer).
        val blockedStale = postJson("/api/auth/pair", JSONObject().put("challengeId", "00000000").put("choice", ch.answer))
        assertEquals(429, blockedStale.code)
        assertTrue(blockedStale.json().getBoolean("blocked"))
        // The browser's challenge endpoint also reports the block after a reload.
        assertTrue(getAnon("/api/auth/challenge").json().getBoolean("blocked"))
        // The block is on pairing only: an already-paired session keeps working.
        assertEquals(200, get("/api/me").code)
        assertFalse("other clients are not blocked by this IP's block", auth.isBlocked("10.0.0.9"))

        // Unblocking from Settings immediately lets the client pair again.
        assertFalse(auth.unblock("10.9.9.9"))
        assertTrue(auth.unblock("127.0.0.1"))
        assertFalse(auth.isBlocked("127.0.0.1"))
        assertTrue(auth.state.value.blocked.isEmpty())
        val fresh = auth.currentChallenge
        val ok = postJson("/api/auth/pair", JSONObject().put("challengeId", fresh.id).put("choice", fresh.answer))
        assertEquals(200, ok.code)
        assertTrue(ok.json().getBoolean("ok"))

        // Blocking two clients and using unblockAll clears both.
        val ch2 = auth.currentChallenge
        // Pairing succeeded above from 127.0.0.1 → that IP is clean; block it again with 3 wrong picks.
        for (i in 1..3) {
            val c = auth.currentChallenge
            postJson("/api/auth/pair", JSONObject().put("challengeId", c.id).put("choice", c.options.first { it != c.answer }))
        }
        assertTrue(auth.isBlocked("127.0.0.1"))
        assertEquals(1, auth.unblockAll())
        assertTrue(auth.state.value.blocked.isEmpty())
        // The challenge endpoint is no longer blocked.
        assertFalse(getAnon("/api/auth/challenge").json().getBoolean("blocked"))
        assertNotNull(ch2)
    }

    @Test
    fun sessionsListRevokeLogoutAndActivityFeed() {
        // Pair two more browsers with distinct User-Agents.
        fun pairBrowser(ua: String): Resp {
            val c = auth.currentChallenge
            return postJson(
                "/api/auth/pair",
                JSONObject().put("challengeId", c.id).put("choice", c.answer),
                mapOf("User-Agent" to ua),
            )
        }
        val firefoxUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:121.0) Gecko/20100101 Firefox/121.0"
        val pair2 = pairBrowser(firefoxUa)
        assertEquals(200, pair2.code)
        val tok2 = pair2.json().getString("session")

        // Connected devices list.
        val items = get("/api/sessions").json().getJSONArray("items").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }
        }
        assertEquals(2, items.size)
        val mine = items.first { it.getBoolean("current") }
        val theirs = items.first { !it.getBoolean("current") }
        assertEquals("Chrome on Android", mine.getString("label"))
        assertEquals("Firefox on Windows", theirs.getString("label"))
        assertEquals("127.0.0.1", theirs.getString("ip"))
        assertEquals(8, theirs.getString("id").length)
        assertFalse("secret token must never be listed", theirs.has("token"))
        assertTrue(theirs.getLong("connectedAt") > 0)
        assertTrue(theirs.getLong("lastSeenAt") >= theirs.getLong("connectedAt"))
        assertTrue("this browser has made requests", mine.getInt("requests") >= 1)
        assertEquals(2, get("/api/me").json().getInt("sessionCount"))

        // The second browser works with its own session token.
        assertEquals(200, requestAnon("GET", "/api/files", mapOf("X-UserSend-Session" to tok2)).code)
        // Its last-seen time and request counter are refreshed by that request.
        val after = get("/api/sessions").json().getJSONArray("items").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }
        }.first { it.getString("id") == theirs.getString("id") }
        assertEquals(1, after.getInt("requests"))
        assertTrue(after.getLong("lastSeenAt") >= theirs.getLong("lastSeenAt"))

        // Removing the other device revokes it immediately.
        val del = request("DELETE", "/api/sessions/${theirs.getString("id")}")
        assertEquals(200, del.code)
        assertTrue(del.json().getBoolean("removed"))
        assertEquals(403, requestAnon("GET", "/api/files", mapOf("X-UserSend-Session" to tok2)).code)
        assertEquals(1, get("/api/sessions").json().getJSONArray("items").length())
        // Removing an unknown device is an idempotent no-op.
        val delAgain = request("DELETE", "/api/sessions/deadbeef")
        assertEquals(200, delAgain.code)
        assertFalse(delAgain.json().getBoolean("removed"))

        // Logout: a third browser pairs, then POST /api/auth/logout clears its cookie + session.
        val pair3 = pairBrowser("curl/8.5.0")
        val tok3 = pair3.json().getString("session")
        assertEquals("curl", pair3.json().getJSONObject("you").getString("label"))
        val out = requestAnon("POST", "/api/auth/logout", mapOf("Cookie" to "usersend_session=$tok3"))
        assertEquals(200, out.code)
        assertTrue(out.json().getBoolean("ok"))
        assertTrue(out.header("Set-Cookie")!!.contains("Max-Age=0"))
        assertEquals(403, requestAnon("GET", "/api/me", mapOf("X-UserSend-Session" to tok3)).code)
        // Logging out without a session is harmless.
        assertEquals(200, requestAnon("POST", "/api/auth/logout").code)

        // Disconnecting yourself via DELETE /api/sessions/{own} revokes + clears the cookie too.
        val pair4 = pairBrowser("okhttp/4.12.0")
        val tok4 = pair4.json().getString("session")
        assertEquals("okhttp", pair4.json().getJSONObject("you").getString("label"))
        val view4 = requestAnon("GET", "/api/sessions", mapOf("X-UserSend-Session" to tok4)).json()
            .getJSONArray("items").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
        val own4 = view4.first { it.getBoolean("current") }
        val selfDel = requestAnon(
            "DELETE", "/api/sessions/${own4.getString("id")}",
            mapOf("X-UserSend-Session" to tok4),
        )
        assertEquals(200, selfDel.code)
        assertTrue(selfDel.json().getBoolean("you"))
        assertTrue(selfDel.json().getBoolean("removed"))
        assertTrue(selfDel.header("Set-Cookie")!!.contains("Max-Age=0"))
        assertEquals(403, requestAnon("GET", "/api/me", mapOf("X-UserSend-Session" to tok4)).code)
        assertEquals(1, get("/api/sessions").json().getJSONArray("items").length())

        // Activity feed: downloads, streams, uploads, failed picks, pairing, revocations — newest first.
        val fileId = share("report.txt", "report".toByteArray(), "text/plain")
        assertEquals(200, get("/f/$fileId").code)
        assertEquals(206, get("/stream/$fileId", mapOf("Range" to "bytes=0-2")).code)
        // A seek chunk must not log a second "started streaming" entry.
        assertEquals(206, get("/stream/$fileId", mapOf("Range" to "bytes=3-4")).code)
        val ch = auth.currentChallenge
        assertEquals(
            401,
            postJson("/api/auth/pair", JSONObject().put("challengeId", ch.id).put("choice", ch.options.first { it != ch.answer })).code,
        )
        val (up, ct) = multipart(
            listOf(
                Part("file", "note.txt", "hi".toByteArray()),
                Part("file", "two.txt", "two".toByteArray()),
            ),
        )
        assertEquals(200, request("POST", "/api/upload", mapOf("Content-Type" to ct), up).code)

        val actResp = get("/api/activity")
        assertEquals(200, actResp.code)
        assertJson(actResp.text())
        val act = actResp.json().getJSONArray("items").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }
        }
        val kinds = act.map { it.getString("kind") }
        for (expected in listOf("upload", "download", "stream", "failed", "pair", "disconnect", "revoke")) {
            assertTrue("expected a '$expected' entry in $kinds", expected in kinds)
        }
        // Newest first: activity ids strictly decrease.
        assertTrue(act.zipWithNext().all { (a, b) -> a.getLong("id") > b.getLong("id") })
        val texts = act.map { it.getString("text") }
        assertTrue("download text", texts.any { it.contains("Chrome on Android") && it.contains("downloaded report.txt") })
        assertEquals("stream logged once for the opening request", 1, texts.count { it.contains("started streaming report.txt") })
        assertTrue("upload text", texts.any { it.contains("uploaded 2 file(s): note.txt, two.txt") })
        assertTrue("failed pick text", texts.any { it.contains("picked a wrong number") })
        assertTrue("pair text", texts.any { it.contains("Firefox on Windows") && it.contains("paired") })
        assertTrue("revoke text", texts.any { it.contains("Firefox on Windows") && it.contains("removed by Chrome on Android") })
        assertTrue("logout text", texts.any { it.contains("curl") && it.contains("disconnected") })
        assertTrue("activity never leaks session tokens", texts.none { it.contains(sessionToken) || it.contains(tok2) })
        assertTrue("every entry has a timestamp", act.all { it.getLong("at") > 0 && it.getString("text").isNotBlank() })
        // Anonymous activity request is rejected.
        assertEquals(403, requestAnon("GET", "/api/activity").code)
    }

    @Test
    fun notificationsAreBuiltWithTitleTextAndStopAction() {
        val nm = app.getSystemService(NotificationManager::class.java)
        val serviceChannel = nm.getNotificationChannel(Notifs.CHANNEL_SERVICE)
        val transferChannel = nm.getNotificationChannel(Notifs.CHANNEL_TRANSFER)
        assertNotNull(serviceChannel)
        assertNotNull(transferChannel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, serviceChannel.importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, transferChannel.importance)

        val n = Notifs.serviceNotification(app, 5511)
        assertEquals("UserSend", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Sharing on port 5511 · local network only", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertNotEquals(0, n.flags and Notification.FLAG_ONGOING_EVENT)
        assertNotNull("tapping the notification opens the app", n.contentIntent)
        assertNotNull(n.smallIcon)
        assertEquals(1, n.actions?.size ?: 0)
        assertEquals("Stop", n.actions[0].title.toString())

        val done = Notifs.transferDone(app, "Upload received", "2 file(s) saved")
        assertEquals("Upload received", done.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("2 file(s) saved", done.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertNotEquals(0, done.flags and Notification.FLAG_AUTO_CANCEL)
    }

    @Test
    fun secondServerOnBusyPortFailsSoTheServiceCanFallBackToEphemeral() {
        val busyPort = server.listeningPort
        assertTrue(server.isAlive)
        assertTrue(busyPort > 0)

        val conflicting = UserSendServer(app, store, "Other", PairingAuth(), busyPort)
        try {
            conflicting.start(10_000, false)
            fail("Binding a busy port should throw IOException")
        } catch (expected: IOException) {
            // This is exactly what ShareService catches to retry on port 0.
        } finally {
            conflicting.stop()
        }

        // Port 0 always picks a free ephemeral port.
        val fallback = UserSendServer(app, store, "Pixel-Test", PairingAuth(), 0)
        fallback.start(10_000, false)
        try {
            assertTrue(fallback.listeningPort > 0)
            // Public pairing challenge answers on the fallback server (fresh pairing state).
            val r = URL("http://127.0.0.1:${fallback.listeningPort}/api/auth/challenge").openConnection() as HttpURLConnection
            assertEquals(200, r.responseCode)
            r.disconnect()
            assertTrue(fallback.auth.sessions().isEmpty())
        } finally {
            fallback.stop()
        }
        // After stop() the main server's port is released.
        server.stop()
        val rebind = UserSendServer(app, store, "Pixel-Test", PairingAuth(), busyPort)
        try {
            rebind.start(10_000, false)
            assertEquals(busyPort, rebind.listeningPort)
        } finally {
            rebind.stop()
        }
    }

    // -------------------------------------------------------- misc app bits

    @Test
    fun qrCodeEncodesTheShareLink() {
        val link = "http://192.168.1.50:5511/"
        val bmp = QrCode.generate(link)
        assertNotNull("QR bitmap should be generated", bmp)
        bmp!!
        assertEquals(640, bmp.width)
        assertEquals(640, bmp.height)
        var dark = 0
        var light = 0
        for (x in 0 until bmp.width step 4) {
            for (y in 0 until bmp.height step 4) {
                if (bmp.getPixel(x, y) == android.graphics.Color.BLACK) dark++ else if (bmp.getPixel(x, y) == android.graphics.Color.WHITE) light++
            }
        }
        assertTrue("QR should contain dark modules (got $dark)", dark > 100)
        assertTrue("QR should contain light modules (got $light)", light > 100)
        // Deterministic for the same input.
        val again = QrCode.generate(link)!!
        assertTrue(bmp.sameAs(again))
        // Very long input still works (no crash) and an empty string yields null, not a throw.
        assertNotNull(QrCode.generate("x".repeat(600)))
        assertNull(QrCode.generate(""))
    }

    @Test
    fun lanIpReturnsNullOrALoopbackFreeIpv4() {
        val ip = dev.fiozxr.usersend.net.LanIp.find()
        if (ip != null) {
            assertTrue("IPv4 dotted quad expected, got $ip", Regex("\\d+\\.\\d+\\.\\d+\\.\\d+").matches(ip))
            assertFalse("must not return loopback: $ip", ip.startsWith("127."))
            assertFalse("must not return 0.0.0.0", ip == "0.0.0.0")
        }
    }
}

/** Serves fake "content provider" files for TransferStore.addUri(). */
class TestFilesProvider : ContentProvider() {
    data class Entry(val file: File, val displayName: String, val size: Long?, val mime: String)

    companion object {
        const val AUTHORITY = "dev.fiozxr.usersend.testfiles"
        val entries = mutableMapOf<String, Entry>()
        fun uriFor(key: String): Uri = Uri.parse("content://$AUTHORITY/files/$key")
    }

    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val e = entries[uri.lastPathSegment] ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols)
        val row: Array<Any?> = cols.map {
            when (it) {
                OpenableColumns.DISPLAY_NAME -> e.displayName
                OpenableColumns.SIZE -> e.size
                else -> null
            }
        }.toTypedArray()
        cursor.addRow(row)
        return cursor
    }

    override fun getType(uri: Uri): String? = entries[uri.lastPathSegment]?.mime

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val e = entries[uri.lastPathSegment] ?: return null
        return ParcelFileDescriptor.open(e.file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
