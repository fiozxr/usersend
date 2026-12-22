package dev.fiozxr.usersend.nsd

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Advertises this device as a UserSend server and discovers other UserSend
 * devices on the same Wi-Fi / hotspot, using the Android NSD (mDNS) API.
 *
 * The advertised TXT record carries only the public identity shown in the
 * Send tab (alias, model, app version, random device fingerprint, protocol
 * version) — never pairing codes or session tokens.
 *
 * Note: NSD works well on normal Wi-Fi but can be flaky when the phone is
 * the hotspot. The "manual connect" field on the Send tab is the reliable
 * fallback.
 */
class NsdDiscovery(
    private val context: Context,
    private val serviceName: String,
    private val port: Int,
    private val txt: Map<String, String> = emptyMap(),
) {
    data class Peer(
        val name: String,
        val host: String,
        val port: Int,
        val alias: String = name.removeSuffix(SERVICE_SUFFIX),
        val deviceModel: String = "",
        val fingerprint: String = "",
        val version: String = "",
        val protocol: Int = 0,
    ) {
        /** Friendly alias shown in the UI; falls back to the service name. */
        val displayName: String get() = alias.ifBlank { name.removeSuffix(SERVICE_SUFFIX) }

        /** Ready-to-open link; the browser shows the pairing code picker. */
        val url: String get() = "http://$host:$port/"
    }

    private val manager = context.getSystemService(NsdManager::class.java)

    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    val peers: StateFlow<List<Peer>> = _peers.asStateFlow()

    // A fresh listener is created for every registration / discovery session so a
    // stale listener can never make the next start() fail with "listener in use".
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private fun newRegistrationListener() = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) = Unit

        override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            if (registrationListener === this) registrationListener = null
            if (advertisedServiceName == serviceName) advertisedServiceName = null
        }

        override fun onServiceUnregistered(info: NsdServiceInfo) {
            if (registrationListener === this) registrationListener = null
            if (advertisedServiceName == serviceName) advertisedServiceName = null
        }

        override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            if (registrationListener === this) registrationListener = null
        }
    }

    private fun newDiscoveryListener() = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) = Unit

        override fun onDiscoveryStopped(type: String) {
            if (discoveryListener === this) discoveryListener = null
        }

        override fun onServiceFound(info: NsdServiceInfo) {
            // Skip our own advertised service (e.g. when this device is sharing
            // and the Send tab is scanning at the same time).
            if (info.serviceName == serviceName || info.serviceName == advertisedServiceName) return
            runCatching {
                manager.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val hostAddress = info.host?.hostAddress ?: return
                        val attrs = readAttributes(info)
                        val fingerprint = attrs["fingerprint"].orEmpty()
                        val ownFingerprint = txt["fingerprint"].orEmpty()
                        if (ownFingerprint.isNotEmpty() && fingerprint == ownFingerprint) return
                        val peer = Peer(
                            name = info.serviceName,
                            host = hostAddress,
                            port = info.port,
                            alias = attrs["alias"]?.trim().orEmpty()
                                .ifBlank { info.serviceName.removeSuffix(SERVICE_SUFFIX) },
                            deviceModel = attrs["deviceModel"].orEmpty(),
                            fingerprint = fingerprint,
                            version = attrs["version"].orEmpty(),
                            protocol = attrs["protocol"]?.trim()?.toIntOrNull() ?: 0,
                        )
                        _peers.update { list ->
                            // One entry per service/fingerprint; a re-resolve (e.g. now
                            // with TXT attributes) replaces the earlier announcement.
                            val kept = list.filterNot {
                                it.name == peer.name ||
                                    (it.host == peer.host && it.port == peer.port) ||
                                    (peer.fingerprint.isNotEmpty() && it.fingerprint == peer.fingerprint)
                            }
                            kept + peer
                        }
                    }
                })
            }
        }

        override fun onServiceLost(info: NsdServiceInfo) {
            _peers.update { list -> list.filterNot { it.name == info.serviceName } }
        }

        override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
            if (discoveryListener === this) discoveryListener = null
        }

        override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
    }

    private fun readAttributes(info: NsdServiceInfo): Map<String, String> = runCatching {
        info.attributes.orEmpty().mapValues { (_, v) -> String(v, Charsets.UTF_8) }
    }.getOrDefault(emptyMap())

    /** Advertise + discover. Used by the sharing service. */
    fun start() {
        if (registrationListener == null) {
            val info = NsdServiceInfo().apply {
                serviceName = this@NsdDiscovery.serviceName
                serviceType = SERVICE_TYPE
                port = this@NsdDiscovery.port
                txt.forEach { (key, value) ->
                    // Some older devices / shadow implementations do not support TXT
                    // records; the mDNS core fields still work without them.
                    runCatching { setAttribute(key, value.take(120)) }
                }
            }
            val listener = newRegistrationListener()
            registrationListener = listener
            advertisedServiceName = serviceName
            runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
                .onFailure {
                    if (registrationListener === listener) registrationListener = null
                    if (advertisedServiceName == serviceName) advertisedServiceName = null
                }
        }
        discover()
    }

    /** Only discover (used by the Send tab, which has no server of its own). */
    fun discoverOnly() = discover()

    private fun discover() {
        if (discoveryListener != null) return
        val listener = newDiscoveryListener()
        discoveryListener = listener
        runCatching { manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { if (discoveryListener === listener) discoveryListener = null }
    }

    fun stop() {
        registrationListener?.let { listener ->
            registrationListener = null
            if (advertisedServiceName == serviceName) advertisedServiceName = null
            runCatching { manager.unregisterService(listener) }
        }
        discoveryListener?.let { listener ->
            discoveryListener = null
            runCatching { manager.stopServiceDiscovery(listener) }
        }
        _peers.value = emptyList()
    }

    companion object {
        const val SERVICE_TYPE = "_usersend._tcp"
        const val SERVICE_SUFFIX = "-UserSend"

        /** Name this process is currently advertising, so discovery can skip it. */
        @Volatile
        private var advertisedServiceName: String? = null
    }
}
