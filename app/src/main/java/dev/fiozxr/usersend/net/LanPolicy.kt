package dev.fiozxr.usersend.net

import dev.fiozxr.usersend.AppSettings

/**
 * Decides whether an incoming app-to-app transfer is accepted automatically.
 * Quick Save accepts every nearby UserSend device; Quick Save for "Favourites"
 * accepts only devices whose address is in the favourites list.
 */
fun shouldAutoAcceptLan(settings: AppSettings, sender: LanPeerInfo): Boolean {
    if (settings.quickSave) return true
    if (!settings.quickSaveFavourites) return false
    val senderUrl = canonicalLanUrl("http://${sender.ip}:${sender.port}/")
    return settings.favourites.any { canonicalLanUrl(it) == senderUrl }
}

private fun canonicalLanUrl(url: String): String = if (url.endsWith("/")) url else "$url/"
