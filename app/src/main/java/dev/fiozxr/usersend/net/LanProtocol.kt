package dev.fiozxr.usersend.net

import android.content.Context
import android.os.Build

/** App-to-app LAN transfer protocol version (separate from the browser web API). */
const val LAN_PROTOCOL = 1

/** Device identity one UserSend app announces to other UserSend apps on the LAN. */
data class LanIdentity(
    val alias: String,
    val deviceModel: String,
    val fingerprint: String,
    val version: String,
    val port: Int,
)

/** Sender details as seen by the receiving app (ip is filled by the server socket). */
data class LanPeerInfo(
    val alias: String,
    val deviceModel: String = "",
    val fingerprint: String = "",
    val version: String = "",
    val port: Int = 0,
    val ip: String = "",
)

/** A reachable UserSend app on the network (discovered via NSD or entered manually). */
data class LanTarget(
    val alias: String,
    val host: String,
    val port: Int,
    val deviceModel: String = "",
    val fingerprint: String = "",
) {
    val baseUrl: String get() = "http://$host:$port"
}

/** A UserSend host on the local network, shown in the web panel's Hosts tab. */
data class LanHost(
    val alias: String,
    val host: String,
    val port: Int,
    val deviceModel: String = "",
    val version: String = "",
    val fingerprint: String = "",
)

/** This device's model name as shown to other UserSend apps. */
fun lanDeviceModel(): String = Build.MODEL?.trim().orEmpty().ifEmpty { "Android" }

/** Installed app version name (falls back to "beta" in tests/preview). */
fun lanAppVersion(context: Context): String = runCatching {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName
}.getOrNull()?.takeIf { it.isNotBlank() } ?: "beta"
