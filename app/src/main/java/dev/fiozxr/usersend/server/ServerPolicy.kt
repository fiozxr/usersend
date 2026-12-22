package dev.fiozxr.usersend.server

import dev.fiozxr.usersend.net.LanPeerInfo
import java.io.File

/**
 * Runtime hooks that let the settings screen steer the embedded server:
 * whether pairing is required, whether uploads are accepted, and what happens
 * after an upload lands on disk.
 */
class ServerPolicy(
    val pairingRequired: () -> Boolean = { true },
    val allowUpload: (PairingAuth.Session) -> Boolean = { true },
    val autoFinish: () -> Boolean = { false },
    val onUploaded: (List<File>, PairingAuth.Session) -> Unit = { _, _ -> },
    /** App-to-app transfers: accept automatically without showing the prompt dialog. */
    val autoAcceptLan: (LanPeerInfo) -> Boolean = { false },
)
