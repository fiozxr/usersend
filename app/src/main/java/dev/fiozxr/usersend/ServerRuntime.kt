package dev.fiozxr.usersend

import dev.fiozxr.usersend.server.PairingAuth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Default port the web server tries to bind to first. */
const val DEFAULT_PORT = 5511

/**
 * Process-wide singleton state describing the sharing server.
 * Written by [dev.fiozxr.usersend.service.ShareService], observed by the UI.
 */
object ServerRuntime {

    data class ServerInfo(
        val running: Boolean = false,
        val ip: String? = null,
        val port: Int = 0,
        /** Pairing code, sessions and activity feed while sharing is active. */
        val auth: PairingAuth? = null,
        val deviceName: String = "",
        val error: String? = null,
    )

    private val _state = MutableStateFlow(ServerInfo())
    val state: StateFlow<ServerInfo> = _state.asStateFlow()

    fun update(transform: (ServerInfo) -> ServerInfo) {
        _state.value = transform(_state.value)
    }
}
