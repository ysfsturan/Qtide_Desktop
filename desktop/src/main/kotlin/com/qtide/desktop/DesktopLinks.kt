package com.qtide.desktop

import com.qtide.core.model.Service
import com.qtide.core.util.LocalHosts
import com.qtide.core.util.UrlCodec

/**
 * Builds the copy-paste links shown in the Add-ons tab and on the root links page.
 * Same formats as the Android app's `LinkFactory`: loopback by default, the PC's LAN IPv4
 * while LAN sharing is on, the stable `pathKey` as the first path segment.
 */
object DesktopLinks {
    const val LOOPBACK = "127.0.0.1"
    private const val LAN_CACHE_MS = 3_000L

    @Volatile
    private var cachedLan: Pair<Long, String?>? = null

    /** Host used in links: the LAN IPv4 while LAN sharing is on and an address exists, else loopback. */
    fun host(lanSharing: Boolean): String = if (lanSharing) lanAddress() ?: LOOPBACK else LOOPBACK

    /**
     * The PC's LAN IPv4 address, cached for a few seconds: the UI asks for it on every
     * one-second refresh tick and enumerating network interfaces each time is wasteful.
     */
    fun lanAddress(): String? {
        val now = System.nanoTime() / 1_000_000L
        val cached = cachedLan
        if (cached != null && now - cached.first < LAN_CACHE_MS) return cached.second
        val fresh = runCatching { LocalHosts.lanIpv4() }.getOrNull()
        cachedLan = now to fresh
        return fresh
    }

    fun mochyLink(pathKey: String, service: Service, port: Int, host: String = LOOPBACK): String =
        "http://$host:$port/$pathKey/${service.slug}"

    fun bitchordLink(pathKey: String, service: Service, port: Int, host: String = LOOPBACK): String =
        "http://$host:$port/$pathKey/bc/${service.slug}"

    /** LastWave addon base URL (no trailing slash: LastWave appends `/manifest.json`, `/search`, `/stream`). */
    fun lastwaveLink(pathKey: String, service: Service, port: Int, host: String = LOOPBACK): String =
        "http://$host:$port/$pathKey/lw/${service.slug}"

    /** BitChord share code: unpadded base64url of `{"url":"<bitChordLink>"}`. */
    fun shareCode(bitChordLink: String): String = UrlCodec.shareCode(bitChordLink)
}
