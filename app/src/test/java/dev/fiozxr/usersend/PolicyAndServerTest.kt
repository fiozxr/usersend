package dev.fiozxr.usersend

import dev.fiozxr.usersend.server.PairingAuth
import dev.fiozxr.usersend.server.ServerPolicy
import dev.fiozxr.usersend.server.TransferStore
import dev.fiozxr.usersend.server.UserSendServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.UUID

/**
 * Checks the settings-driven server policy: Quick Save / favourites gating
 * uploads, and "Require PIN" off giving open access without stored sessions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PolicyAndServerTest {

    private lateinit var app: UsersendApplication
    private lateinit var store: TransferStore
    private lateinit var server: UserSendServer
    private lateinit var auth: PairingAuth
    private lateinit var base: String

    private val browserUa =
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36"

    @Volatile private var pairingRequired = true
    @Volatile private var uploadAllowed: (PairingAuth.Session) -> Boolean = { true }
    private var uploadedCount = 0

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as UsersendApplication
        store = app.store
        store.receivedDir.listFiles()?.forEach { it.delete() }
        auth = PairingAuth()
        server = UserSendServer(
            app,
            store,
            "Policy-Test",
            auth,
            0,
            ServerPolicy(
                pairingRequired = { pairingRequired },
                allowUpload = { session -> uploadAllowed(session) },
                autoFinish = { true },
                onUploaded = { files, _ -> uploadedCount += files.size },
            ),
        )
        server.start(10_000, false)
        base = "http://127.0.0.1:${server.listeningPort}"
    }

    @After
    fun tearDown() {
        server.stop()
    }

    // ---------------------------------------------------------------- helpers

    private data class Resp(val code: Int, val body: String)

    private fun send(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ): Resp {
        // No fixed-length streaming mode: JDK HttpURLConnection drops error bodies otherwise.
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.instanceFollowRedirects = false
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (body != null) {
            conn.setRequestProperty("Content-Length", body.size.toString())
            conn.doOutput = true
            conn.outputStream.use { it.write(body) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        val text = stream?.use { it.readBytes() }?.toString(Charsets.UTF_8) ?: ""
        conn.disconnect()
        return Resp(code, text)
    }

    private fun get(path: String, headers: Map<String, String> = emptyMap()) =
        send("GET", path, headers)

    private fun postJson(path: String, json: JSONObject, headers: Map<String, String> = emptyMap()) =
        send(
            "POST",
            path,
            headers + ("Content-Type" to "application/json"),
            json.toString().toByteArray(Charsets.UTF_8),
        )

    private fun upload(token: String?, filename: String): Resp {
        val boundary = "----PolicyTest${UUID.randomUUID().toString().take(8)}"
        val out = ByteArrayOutputStream()
        out.write("--$boundary\r\n".toByteArray())
        out.write(
            "Content-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\n"
                .toByteArray(Charsets.UTF_8),
        )
        out.write("Content-Type: text/plain\r\n\r\n".toByteArray())
        out.write("payload-$filename".toByteArray(Charsets.UTF_8))
        out.write("\r\n--$boundary--\r\n".toByteArray())
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = "multipart/form-data; boundary=$boundary"
        headers["User-Agent"] = browserUa
        if (token != null) headers["X-UserSend-Session"] = token
        return send("POST", "/api/upload", headers, out.toByteArray())
    }

    private fun pairBrowser(): Pair<String, String> {
        val challenge = JSONObject(get("/api/auth/challenge", mapOf("User-Agent" to browserUa)).body)
        val paired = postJson(
            "/api/auth/pair",
            JSONObject()
                .put("challengeId", challenge.getString("challengeId"))
                .put("choice", auth.currentChallenge.answer),
            mapOf("User-Agent" to browserUa),
        )
        assertEquals(200, paired.code)
        val json = JSONObject(paired.body)
        return json.getString("session") to json.getJSONObject("you").getString("id")
    }

    // ------------------------------------------------------------------ tests

    @Test
    fun quickSaveBlocksUploadsUntilDeviceIsFavourite() {
        val (token, sessionId) = pairBrowser()

        // Quick Save is off and this device is not a favourite → uploads are paused.
        uploadAllowed = { false }
        val paused = upload(token, "blocked.txt")
        assertEquals(403, paused.code)
        assertTrue(JSONObject(paused.body).optBoolean("paused"))
        assertFalse(File(store.receivedDir, "blocked.txt").exists())
        assertTrue(store.receivedFiles().isEmpty())
        assertEquals(0, uploadedCount)

        // Marking the session as favourite lets the "Quick Save for Favourites" policy accept it.
        assertTrue(auth.setFavourite(sessionId, true))
        uploadAllowed = { session -> session.favourite }
        val ok = upload(token, "from-favourite.txt")
        assertEquals(200, ok.code)
        assertEquals(1, JSONObject(ok.body).getJSONArray("files").length())
        assertTrue(File(store.receivedDir, "from-favourite.txt").exists())
        assertEquals(1, uploadedCount)
        // autoFinish=true → no "Upload received" notification is posted.
        assertTrue(File(store.receivedDir, "from-favourite.txt").readText().contains("payload-from-favourite.txt"))

        // The web panel's session list exposes the favourite flag.
        val sessions = JSONObject(
            get("/api/sessions", mapOf("X-UserSend-Session" to token)).body,
        )
        assertTrue(sessions.getJSONArray("items").getJSONObject(0).getBoolean("favourite"))

        // Revoking the device blocks it again (and it is no longer listed).
        assertTrue(auth.revoke(sessionId))
        assertEquals(403, upload(token, "after-revoke.txt").code)
        assertFalse(File(store.receivedDir, "after-revoke.txt").exists())
    }

    @Test
    fun requirePinOffGivesOpenAccessWithoutStoredSessions() {
        pairingRequired = false

        val me = get("/api/me", mapOf("User-Agent" to browserUa))
        assertEquals(200, me.code)
        val meJson = JSONObject(me.body)
        assertEquals("Policy-Test", meJson.getString("device"))
        assertEquals("open", meJson.getJSONObject("you").getString("id"))
        assertEquals("Chrome on Android", meJson.getJSONObject("you").getString("label"))
        assertEquals(0, meJson.getInt("sessionCount"))
        assertTrue(auth.sessions().isEmpty())

        // Open sessions are not stored, so the list stays empty.
        val sessions = get("/api/sessions", mapOf("User-Agent" to browserUa))
        assertEquals(200, sessions.code)
        assertEquals(0, JSONObject(sessions.body).getJSONArray("items").length())

        // Uploads work without pairing while Require PIN is off.
        val up = upload(null, "open.txt")
        assertEquals(200, up.code)
        assertTrue(File(store.receivedDir, "open.txt").exists())
        assertEquals(1, uploadedCount)

        // Turning Require PIN back on closes anonymous access again.
        pairingRequired = true
        assertEquals(403, get("/api/me", mapOf("User-Agent" to browserUa)).code)
        assertEquals(403, upload(null, "denied.txt").code)
        assertFalse(File(store.receivedDir, "denied.txt").exists())
    }
}
