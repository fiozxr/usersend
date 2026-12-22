package dev.fiozxr.usersend

import android.app.Application
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import dev.fiozxr.usersend.notif.Notifs
import dev.fiozxr.usersend.nsd.NsdDiscovery
import dev.fiozxr.usersend.server.PairingAuth
import dev.fiozxr.usersend.server.TransferStore
import dev.fiozxr.usersend.service.ShareService
import dev.fiozxr.usersend.ui.canonicalUrl
import dev.fiozxr.usersend.ui.formatBytes
import dev.fiozxr.usersend.ui.normalizeAddress
import dev.fiozxr.usersend.ui.urlLabel
import dev.fiozxr.usersend.ui.visualId
import dev.fiozxr.usersend.ui.visualIdLabel
import dev.fiozxr.usersend.util.TreeWalker
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNsdManager
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL

/**
 * Feature checks for the non-HTTP pieces: NSD advertise/discover, the
 * foreground ShareService lifecycle, and the small UI helpers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppComponentsTest {

    private lateinit var context: Application
    private lateinit var nsdManager: NsdManager
    private lateinit var shadowNsd: ShadowNsdManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        nsdManager = context.getSystemService(NsdManager::class.java)
        shadowNsd = shadowOf(nsdManager)
    }

    private fun field(obj: Any, name: String): Any? =
        obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(obj)

    private fun serviceInfo(
        name: String,
        port: Int,
        host: String? = null,
    ) = NsdServiceInfo().apply {
        serviceName = name
        serviceType = NsdDiscovery.SERVICE_TYPE
        this.port = port
        if (host != null) setHost(InetAddress.getByName(host))
    }

    // ------------------------------------------------------------------- NSD

    @Test
    fun nsdAdvertisesServiceNameTypePortAndPublicTxtIdentity() {
        val discovery = NsdDiscovery(context, "Pixel-UserSend", 5511)
        discovery.start()

        val regListener = field(discovery, "registrationListener") as? NsdManager.RegistrationListener
        assertNotNull("registration listener registered", regListener)
        val info = shadowNsd.getRegisteredServiceInfo(regListener!!)
        assertNotNull(info)
        assertEquals("Pixel-UserSend", info!!.serviceName)
        assertEquals("_usersend._tcp", info.serviceType)
        assertEquals(5511, info.port)
        assertTrue(
            "with no TXT passed, pairing codes stay on the sender's screen; NSD advertises no secrets",
            info.attributes.isNullOrEmpty(),
        )
        assertEquals(
            "exactly one discovery listener for the service type",
            1,
            shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE)?.size,
        )

        // Calling start() twice must not register a second listener or throw.
        discovery.start()
        assertEquals(1, shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE)?.size)

        // stop() unregisters everything; start() works again afterwards.
        discovery.stop()
        assertNull(field(discovery, "registrationListener"))
        assertNull(field(discovery, "discoveryListener"))
        assertNull(shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE))

        discovery.start()
        assertNotNull(field(discovery, "registrationListener"))
        assertEquals(1, shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE)?.size)
        discovery.stop()
    }

    @Test
    fun nsdAdvertisedNameIsIgnoredWhenAnotherScannerDiscoversIt() {
        val advertiser = NsdDiscovery(context, "ThisPhone-UserSend", 5511)
        advertiser.start()

        // The Receive tab creates its own discovery-only instance in the same process.
        val scanner = NsdDiscovery(context, "probe", 0)
        scanner.discoverOnly()
        val listeners = shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE)!!
        assertEquals("advertiser + scanner listeners", 2, listeners.size)
        val scannerListener = listeners.first { it !== field(advertiser, "discoveryListener") }

        scannerListener.onServiceFound(serviceInfo("ThisPhone-UserSend", 5511, "192.168.1.9"))
        assertNull(
            "own service must not be resolved",
            shadowNsd.getResolveListeners(serviceInfo("ThisPhone-UserSend", 5511)),
        )
        assertTrue(scanner.peers.value.isEmpty())

        advertiser.stop()
        scanner.stop()
    }

    @Test
    fun nsdDiscoversResolvesUpdatesAndRemovesPeers() {
        val discovery = NsdDiscovery(context, "MyPhone-UserSend", 5511)
        discovery.start()
        val listener = shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE)!![0]

        // Own advertised service is skipped.
        listener.onServiceFound(serviceInfo("MyPhone-UserSend", 5511))
        assertNull(shadowNsd.getResolveListeners(serviceInfo("MyPhone-UserSend", 5511)))

        // A discovered peer becomes a plain http link; pairing happens in the browser.
        val peerInfo = serviceInfo("Other-UserSend", 5512)
        listener.onServiceFound(peerInfo)
        val resolvers = shadowNsd.getResolveListeners(peerInfo)
        assertEquals(1, resolvers!!.size)
        resolvers[0].onServiceResolved(serviceInfo("Other-UserSend", 5512, "192.168.1.7"))
        val p = discovery.peers.value.single()
        assertEquals("Other-UserSend", p.name)
        assertEquals("192.168.1.7", p.host)
        assertEquals(5512, p.port)
        assertEquals("http://192.168.1.7:5512/", p.url)

        // Duplicate announcement does not duplicate the peer.
        listener.onServiceFound(peerInfo)
        shadowNsd.getResolveListeners(peerInfo)!!.last()
            .onServiceResolved(serviceInfo("Other-UserSend", 5512, "192.168.1.7"))
        assertEquals(1, discovery.peers.value.size)

        // A second peer gets its own link.
        val plain = serviceInfo("Plain-UserSend", 80)
        listener.onServiceFound(plain)
        shadowNsd.getResolveListeners(plain)!![0]
            .onServiceResolved(serviceInfo("Plain-UserSend", 80, "10.0.0.5"))
        assertEquals(2, discovery.peers.value.size)
        assertEquals("http://10.0.0.5:80/", discovery.peers.value.first { it.name == "Plain-UserSend" }.url)

        // Resolution failure is ignored gracefully.
        val ghost = serviceInfo("Ghost-UserSend", 9999)
        listener.onServiceFound(ghost)
        shadowNsd.getResolveListeners(ghost)!![0]
            .onResolveFailed(ghost, NsdManager.FAILURE_INTERNAL_ERROR)
        assertEquals(2, discovery.peers.value.size)

        // One peer disappearing removes only that peer.
        listener.onServiceLost(serviceInfo("Other-UserSend", 5512))
        assertEquals(listOf("Plain-UserSend"), discovery.peers.value.map { it.name })

        // stop() clears the list and unregisters.
        discovery.stop()
        assertTrue(discovery.peers.value.isEmpty())
        assertNull(shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE))
    }

    @Test
    fun nsdAdvertisesTxtIdentityAndResolvesPeerMetadata() {
        val advertiser = NsdDiscovery(
            context,
            "Alice-UserSend",
            5511,
            mapOf(
                "alias" to "Alice",
                "deviceModel" to "Pixel 9",
                "version" to "0.4.0-beta",
                "fingerprint" to "aabbccddeeff0011",
                "protocol" to "1",
            ),
        )
        advertiser.start()
        val regListener = field(advertiser, "registrationListener") as? NsdManager.RegistrationListener
        val info = shadowNsd.getRegisteredServiceInfo(regListener!!)
        assertNotNull(info)
        val attrs = info!!.attributes.orEmpty().mapValues { String(it.value, Charsets.UTF_8) }
        if (attrs.isNotEmpty()) {
            assertEquals("Alice", attrs["alias"])
            assertEquals("Pixel 9", attrs["deviceModel"])
            assertEquals("0.4.0-beta", attrs["version"])
            assertEquals("aabbccddeeff0011", attrs["fingerprint"])
            assertEquals("1", attrs["protocol"])
        }

        val scanner = NsdDiscovery(context, "probe", 0, mapOf("fingerprint" to "aabbccddeeff0011"))
        scanner.discoverOnly()
        val listeners = shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE)!!
        val scannerListener = listeners.first { it !== field(advertiser, "discoveryListener") }

        // A resolved peer with TXT attributes carries alias/model/version/fingerprint.
        val peerInfo = NsdServiceInfo().apply {
            serviceName = "Bob-UserSend"
            serviceType = NsdDiscovery.SERVICE_TYPE
            port = 6123
            setHost(InetAddress.getByName("192.168.1.44"))
            runCatching { setAttribute("alias", "Bob Phone") }
            runCatching { setAttribute("deviceModel", "Pixel 8") }
            runCatching { setAttribute("version", "0.4.0-beta") }
            runCatching { setAttribute("fingerprint", "1122334455667788") }
            runCatching { setAttribute("protocol", "1") }
        }
        scannerListener.onServiceFound(peerInfo)
        shadowNsd.getResolveListeners(peerInfo)!![0].onServiceResolved(peerInfo)
        val peer = scanner.peers.value.single()
        assertEquals("Bob-UserSend", peer.name)
        if (!peerInfo.attributes.isNullOrEmpty()) {
            assertEquals("Bob Phone", peer.alias)
            assertEquals("Bob Phone", peer.displayName)
            assertEquals("Pixel 8", peer.deviceModel)
            assertEquals("0.4.0-beta", peer.version)
            assertEquals("1122334455667788", peer.fingerprint)
            assertEquals(1, peer.protocol)
            assertEquals("http://192.168.1.44:6123/", peer.url)
        } else {
            // Shadow implementation without TXT support: name fallback still works.
            assertEquals("Bob", peer.displayName)
        }

        // Own fingerprint is skipped even if the service name differs.
        val ownAgain = NsdServiceInfo().apply {
            serviceName = "Renamed-UserSend"
            serviceType = NsdDiscovery.SERVICE_TYPE
            port = 5511
            setHost(InetAddress.getByName("192.168.1.9"))
            runCatching { setAttribute("fingerprint", "aabbccddeeff0011") }
        }
        scannerListener.onServiceFound(ownAgain)
        shadowNsd.getResolveListeners(ownAgain)?.get(0)?.onServiceResolved(ownAgain)
        assertEquals(1, scanner.peers.value.size)

        advertiser.stop()
        scanner.stop()
    }

    @Test
    fun shareServiceAdvertisesTxtAndServesHostsEndpoint() {
        val app = RuntimeEnvironment.getApplication() as UsersendApplication
        app.getSharedPreferences("usersend_settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.settings.setAlias("Host-Test")
        ServerRuntime.update { ServerRuntime.ServerInfo() }
        val intent = Intent(app, ShareService::class.java).putExtra(ShareService.EXTRA_PORT, 0)
        val controller = Robolectric.buildService(ShareService::class.java, intent)
        val service = controller.create().startCommand(0, 1).get()
        try {
            val state = ServerRuntime.state.value
            assertTrue(state.running)
            // ShareService registered its NSD service with public TXT identity attributes.
            val nsdObj = field(service, "nsd")
            assertNotNull(nsdObj)
            val regListener = field(nsdObj!!, "registrationListener") as? NsdManager.RegistrationListener
            assertNotNull(regListener)
            val reg = shadowNsd.getRegisteredServiceInfo(regListener!!)
            assertNotNull(reg)
            assertEquals("Host-Test-UserSend", reg!!.serviceName)
            val attrs = reg.attributes.orEmpty().mapValues { String(it.value, Charsets.UTF_8) }
            if (attrs.isNotEmpty()) {
                assertEquals("Host-Test", attrs["alias"])
                assertEquals("1", attrs["protocol"])
                assertEquals(app.settings.deviceId, attrs["fingerprint"])
            }
            val auth = state.auth!!
            val ch = httpGet("http://127.0.0.1:${state.port}/api/auth/challenge")
            assertEquals(200, ch.first)
            val chJson = JSONObject(ch.second)
            val pair = httpPostJson(
                "http://127.0.0.1:${state.port}/api/auth/pair",
                JSONObject().put("challengeId", chJson.getString("challengeId")).put("choice", auth.currentChallenge.answer),
            )
            assertEquals(200, pair.first)
            val token = JSONObject(pair.second).getString("session")
            val (hostsCode, hostsBody) = httpGet(
                "http://127.0.0.1:${state.port}/api/hosts",
                mapOf("X-UserSend-Session" to token),
            )
            assertEquals(200, hostsCode)
            val hosts = JSONObject(hostsBody).getJSONArray("items")
            assertEquals(1, hosts.length())
            val own = hosts.getJSONObject(0)
            assertEquals("Host-Test", own.getString("alias"))
            assertTrue(own.getBoolean("current"))
            assertEquals(state.port, own.getInt("port"))
        } finally {
            controller.destroy()
        }
    }

    // ---------------------------------------------------------- ShareService

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            code to (stream?.use { it.readBytes() }?.toString(Charsets.UTF_8) ?: "")
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPostJson(url: String, json: JSONObject, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        conn.setRequestProperty("Content-Type", "application/json")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        conn.setFixedLengthStreamingMode(bytes.size)
        return try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            code to (stream?.use { it.readBytes() }?.toString(Charsets.UTF_8) ?: "")
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun shareServiceStartsServerAdvertisesAndServesRequests() {
        val intent = Intent(context, ShareService::class.java).putExtra(ShareService.EXTRA_PORT, 0)
        val controller = Robolectric.buildService(ShareService::class.java, intent)
        val service = controller.create().startCommand(0, 1).get()

        val state = ServerRuntime.state.value
        assertTrue("runtime reports running", state.running)
        assertTrue("server bound an ephemeral port", state.port in 1..65535)
        val auth = state.auth
        assertNotNull("pairing state is exposed while sharing", auth)
        assertEquals(PairingAuth.MAX_FAILURES, 3)
        assertEquals(4, auth!!.currentChallenge.options.size)
        assertFalse(state.deviceName.isBlank())
        assertNull(state.error)

        // Foreground notification attached.
        val shadowService = shadowOf(service)
        assertTrue("startForeground called", shadowService.isLastForegroundNotificationAttached())
        val notif = shadowService.lastForegroundNotification
        assertEquals(Notifs.NOTIF_SERVICE, shadowService.lastForegroundNotificationId)
        assertEquals("UserSend", notif.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(notif.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("port ${state.port}"))

        // NSD discovery listener exists for our service type.
        val listeners = shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE)
        assertNotNull("NSD discovery started", listeners)
        assertEquals(1, listeners!!.size)

        // The real server requires pairing: anonymous access is forbidden, and the
        // browser pairs through the real HTTP flow by picking the sender's answer.
        val base = "http://127.0.0.1:${state.port}"
        val (forbidden, _) = httpGet("$base/api/me")
        assertEquals(403, forbidden)
        val (chCode, chBody) = httpGet("$base/api/auth/challenge")
        assertEquals(200, chCode)
        val challenge = JSONObject(chBody)
        assertEquals(state.deviceName, challenge.getString("device"))
        val (pairCode, pairBody) = httpPostJson(
            "$base/api/auth/pair",
            JSONObject().put("challengeId", challenge.getString("challengeId")).put("choice", auth.currentChallenge.answer),
            mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36"),
        )
        assertEquals(200, pairCode)
        val paired = JSONObject(pairBody)
        assertEquals("Chrome on Android", paired.getJSONObject("you").getString("label"))
        val session = paired.getString("session")
        val (code, body) = httpGet("$base/api/me", mapOf("X-UserSend-Session" to session))
        assertEquals(200, code)
        assertEquals(state.deviceName, JSONObject(body).getString("device"))
        assertEquals(1, auth.sessions().size)
        assertEquals(1, ServerRuntime.state.value.auth!!.sessions().size)

        // A second start command while running is a no-op (same port, no crash).
        service.onStartCommand(intent, 0, 2)
        assertEquals(state.port, ServerRuntime.state.value.port)

        // Destroying the service stops the server and resets runtime state.
        val port = state.port
        controller.destroy()
        assertFalse(ServerRuntime.state.value.running)
        assertNull("pairing state is dropped with the server", ServerRuntime.state.value.auth)
        assertNull(shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE))
        val refused = runCatching {
            Socket("127.0.0.1", port).use { it.getOutputStream().write(0) }
        }.isFailure
        assertTrue("server socket closed after onDestroy", refused)
    }

    @Test
    fun shareServiceStopActionStopsItselfWithoutStartingServer() {
        val stopIntent = Intent(context, ShareService::class.java).setAction(ShareService.ACTION_STOP)
        val controller = Robolectric.buildService(ShareService::class.java, stopIntent)
        val service = controller.create().startCommand(0, 1).get()
        assertTrue(shadowOf(service).isStoppedBySelf())
        assertFalse(ServerRuntime.state.value.running)
        assertNull(shadowNsd.getDiscoveryListeners(NsdDiscovery.SERVICE_TYPE))
        controller.destroy()
    }

    // --------------------------------------------------------- UI helpers

    @Test
    fun formatBytesIsHumanReadable() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("512 B", formatBytes(512))
        assertEquals("1.0 KB", formatBytes(1024))
        assertEquals("1.5 MB", formatBytes(1024L * 1024 * 3 / 2))
        assertEquals("2.0 GB", formatBytes(2L * 1024 * 1024 * 1024))
        assertEquals("Unknown size", formatBytes(-1))
    }

    @Test
    fun normalizeAddressAcceptsHostsAndFullLinksOnly() {
        assertEquals("http://192.168.43.1:5511", normalizeAddress("192.168.43.1:5511"))
        assertEquals("http://192.168.43.1:5511", normalizeAddress("  192.168.43.1:5511  "))
        assertEquals(
            "http://192.168.43.1:5511/",
            normalizeAddress("http://192.168.43.1:5511/"),
        )
        assertEquals("https://phone.local:5511", normalizeAddress("https://phone.local:5511"))
        assertEquals("HTTP://Host:80/x", normalizeAddress("HTTP://Host:80/x"))
        assertNull(normalizeAddress(""))
        assertNull(normalizeAddress("   "))
        assertNull(normalizeAddress("?x=abc"))
        assertNull(normalizeAddress("/only/path"))
        assertNull(normalizeAddress("http://"))
    }

    @Test
    fun visualIdUrlsAndCanonicalLinks() {
        assertEquals("9", visualId("192.168.43.9"))
        assertEquals("#9 #5", visualIdLabel(listOf("192.168.1.9", "10.0.0.5", "192.168.1.9")))
        assertEquals("http://192.168.1.7:5511/", canonicalUrl("http://192.168.1.7:5511"))
        assertEquals("http://192.168.1.7:5511/", canonicalUrl("http://192.168.1.7:5511/"))
        assertEquals("192.168.1.7:5511", urlLabel("http://192.168.1.7:5511/"))
        assertEquals("my-host", urlLabel("https://my-host/"))
    }

    // ------------------------------------------------- settings & stores

    @Test
    fun settingsStoreDefaultsTogglesAndPersistence() {
        val app = RuntimeEnvironment.getApplication() as UsersendApplication
        app.getSharedPreferences("usersend_settings", Context.MODE_PRIVATE).edit().clear().commit()
        val store = SettingsStore(app)
        val d = store.current
        assertEquals(ThemeMode.SYSTEM, d.themeMode)
        assertEquals(ColorMode.SYSTEM, d.colorMode)
        assertEquals("system", d.language)
        assertTrue(d.animations)
        assertTrue(d.quickSave)
        assertFalse(d.quickSaveFavourites)
        assertTrue(d.requirePin)
        assertTrue(d.saveMediaToGallery)
        assertFalse(d.autoFinish)
        assertTrue(d.saveToHistory)
        assertFalse(d.advanced)
        assertEquals(DEFAULT_PORT, d.port)
        assertTrue(d.favourites.isEmpty())
        assertEquals("single", d.sendMode)

        // Quick Save modes are mutually exclusive, like the reference dialog.
        store.setQuickSave(false)
        assertFalse(store.current.quickSave)
        store.setQuickSaveFavourites(true)
        assertTrue(store.current.quickSaveFavourites)
        assertFalse(store.current.quickSave)
        store.setQuickSave(true)
        assertTrue(store.current.quickSave)
        assertFalse(store.current.quickSaveFavourites)

        store.setThemeMode(ThemeMode.DARK)
        store.setColorMode(ColorMode.OLED)
        store.setLanguage("en")
        store.setAnimations(false)
        store.setRequirePin(false)
        store.setSaveMediaToGallery(false)
        store.setAutoFinish(true)
        store.setSaveToHistory(false)
        store.setAdvanced(true)
        store.setPort(80) // clamped to 1024
        assertEquals(1024, store.current.port)
        store.setPort(70_000) // clamped to 65535
        assertEquals(65535, store.current.port)
        store.setPort(6123)
        store.setAlias("  My Phone  ")
        assertEquals("My Phone", store.current.alias)
        store.setAlias("   ")
        assertEquals("My Phone", store.current.alias)
        store.setSendMode("multiple")
        store.addFavourite("http://192.168.1.7:5511/")
        store.addFavourite("http://10.0.0.5:5511/")
        store.removeFavourite("http://10.0.0.5:5511/")

        val reloaded = SettingsStore(app).current
        assertEquals(ThemeMode.DARK, reloaded.themeMode)
        assertEquals(ColorMode.OLED, reloaded.colorMode)
        assertEquals("en", reloaded.language)
        assertFalse(reloaded.animations)
        assertFalse(reloaded.requirePin)
        assertFalse(reloaded.saveMediaToGallery)
        assertTrue(reloaded.autoFinish)
        assertFalse(reloaded.saveToHistory)
        assertTrue(reloaded.advanced)
        assertEquals(6123, reloaded.port)
        assertEquals("My Phone", reloaded.alias)
        assertEquals(setOf("http://192.168.1.7:5511/"), reloaded.favourites)
        assertEquals("multiple", reloaded.sendMode)

        val alias = AliasGenerator.random()
        assertTrue(alias.contains(' '))
        assertTrue(alias.isNotBlank())
    }

    @Test
    fun historyStorePersistsEntriesWithFilePath() {
        val app = RuntimeEnvironment.getApplication() as UsersendApplication
        app.getSharedPreferences("usersend_history", Context.MODE_PRIVATE).edit().clear().commit()
        val history = HistoryStore(app)
        val a = history.add("a.txt", 12, at = 1000L, source = "Chrome on Android", path = "/tmp/a.txt")
        val b = history.add("b.bin", 999, at = 2000L, source = "Firefox on Linux", path = "/tmp/b.bin")
        assertEquals(listOf("b.bin", "a.txt"), history.state.value.map { it.name })
        assertEquals("/tmp/b.bin", history.state.value.first().path)

        val reloaded = HistoryStore(app).state.value
        assertEquals(2, reloaded.size)
        assertEquals(a.path, reloaded.first { it.id == a.id }.path)
        assertEquals("Chrome on Android", reloaded.first { it.id == a.id }.source)

        history.remove(a.id)
        assertEquals(listOf(b.id), history.state.value.map { it.id })
        history.clear()
        assertTrue(HistoryStore(app).state.value.isEmpty())
    }

    @Test
    fun transferStoreSharesTextAndLocalFiles() {
        val app = RuntimeEnvironment.getApplication() as UsersendApplication
        val store = TransferStore(app)
        val text = store.addText("hello from UserSend")
        assertTrue(text.name.endsWith(".txt"))
        assertEquals("text/plain", text.mime)
        assertEquals(
            "hello from UserSend",
            store.openInputStream(text)!!.use { it.readBytes().toString(Charsets.UTF_8) },
        )
        assertEquals(text.id, store.get(text.id)?.id)

        val file = File(app.cacheDir, "note.txt").apply { writeText("local file") }
        val local = store.addLocalFile(file, "Shared.txt", "text/plain")
        assertEquals("Shared.txt", local.name)
        assertEquals(
            "local file",
            store.openInputStream(local)!!.use { it.readBytes().toString(Charsets.UTF_8) },
        )
        store.remove(local.id)
        assertNull(store.get(local.id))

        val tree = TreeWalker.collectFiles(app, Uri.parse("content://dev.fiozxr.usersend.invalid/tree/nope"))
        assertTrue(tree.isEmpty())
    }

    // ------------------------------------------------- app auto-start

    @Test
    fun openingTheAppAutoStartsTheSharingServiceOnce() {
        val app = RuntimeEnvironment.getApplication() as UsersendApplication
        ServerRuntime.update { ServerRuntime.ServerInfo() }
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedService != null) {
            // drain any leftovers from earlier setup
        }
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        try {
            app.onAppForeground(activity)
            val started = shadowApp.nextStartedService
            assertNotNull("app foreground must start ShareService", started)
            assertEquals(ShareService::class.java.name, started!!.component?.className)
            assertFalse(
                "no explicit port → ShareService uses the port from Settings",
                started.hasExtra(ShareService.EXTRA_PORT),
            )

            // Already running: bringing the app forward again does not start it twice.
            ServerRuntime.update { it.copy(running = true) }
            app.onAppForeground(activity)
            assertNull(shadowApp.nextStartedService)

            // After the user stopped it, reopening the app starts it again.
            ServerRuntime.update { ServerRuntime.ServerInfo() }
            app.onAppForeground(activity)
            assertNotNull("service is started again after a stop + reopen", shadowApp.nextStartedService)
        } finally {
            ServerRuntime.update { ServerRuntime.ServerInfo() }
        }
    }

    @Test
    fun shareServiceRestartUsesNewAliasAndFreshPairingState() {
        val app = RuntimeEnvironment.getApplication() as UsersendApplication
        app.getSharedPreferences("usersend_settings", Context.MODE_PRIVATE).edit().clear().commit()
        val store = app.settings
        store.setAlias("First Name")
        val intent = Intent(app, ShareService::class.java).putExtra(ShareService.EXTRA_PORT, 0)
        val controller = Robolectric.buildService(ShareService::class.java, intent)
        controller.create().startCommand(0, 1)
        val firstAuth = ServerRuntime.state.value.auth
        assertNotNull(firstAuth)
        assertEquals("First Name", ServerRuntime.state.value.deviceName)

        store.setAlias("Second Name")
        val restart = Intent(app, ShareService::class.java)
            .setAction(ShareService.ACTION_RESTART)
            .putExtra(ShareService.EXTRA_PORT, 0)
        controller.get().onStartCommand(restart, 0, 2)
        val state = ServerRuntime.state.value
        assertTrue(state.running)
        assertEquals("Second Name", state.deviceName)
        assertNotNull(state.auth)
        assertTrue("restart creates a fresh pairing challenge", state.auth !== firstAuth)
        assertTrue(state.auth!!.sessions().isEmpty())
        controller.destroy()
        ServerRuntime.update { ServerRuntime.ServerInfo() }
    }
}
