package com.neutrino.shared.core.api

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * How safe the connection to a server is, with the words to say about it — `ServerConnection` in
 * neutrino_shared_ios, which decides the same way (wcherry/neutrino#403).
 *
 * Self-hosted servers may be reached over plain `http://`. File contents are end-to-end encrypted
 * either way, but the password, the session, calendars and comments are readable to anyone on the
 * route, so an address like that is used only after the user has accepted a warning.
 *
 * [address] is one [NeutrinoAppConfig.normalizeServerUrl] has tidied.
 */
data class ServerConnection(val address: String) {
    enum class Safety {
        /** `https://`, or this very device, where nothing travels over a network. */
        Secure,

        /** Not encrypted, on what looks like the user's own network. */
        UnencryptedNearby,

        /** Not encrypted, across the internet. */
        Unencrypted,
    }

    private val url = address.toHttpUrlOrNull()

    /** The host (and port) to show the user. */
    val name: String = url?.let { it.host + if (it.port == okhttp3.HttpUrl.defaultPort(it.scheme)) "" else ":${it.port}" }
        ?: address.substringAfter("://")

    val safety: Safety = when {
        url == null || url.isHttps || isThisDevice(url.host) -> Safety.Secure
        isNearby(url.host) -> Safety.UnencryptedNearby
        else -> Safety.Unencrypted
    }

    val isSecure: Boolean get() = safety == Safety.Secure

    /** The server in one line of Settings. */
    val label: String get() = if (isSecure) name else "Not secure: $name"

    val warningTitle: String
        get() = if (safety == Safety.Unencrypted) "Your password could be stolen" else "This connection isn’t encrypted"

    val warning: String
        get() = when (safety) {
            Safety.Secure -> ""
            Safety.UnencryptedNearby ->
                "Anyone on the same network can read what you send to $name, including your password, calendar and " +
                    "comments. The contents of your files stay encrypted. Continue only on a network you trust."
            Safety.Unencrypted ->
                "$name isn’t on your local network, and the connection to it isn’t encrypted. Anyone between you and " +
                    "the server can read your password and take over your account. Use an https:// address instead."
        }

    private companion object {
        val NEARBY_SUFFIXES = listOf(".local", ".lan", ".home.arpa", ".internal")
        val NEARBY_IPV6 = Regex("^(f[cd][0-9a-f]{2}|fe[89ab][0-9a-f]):.*")

        fun isThisDevice(host: String) =
            host == "localhost" || host.endsWith(".localhost") || host == "::1" || ipv4(host)?.first() == 127

        fun isNearby(host: String): Boolean {
            val ip = ipv4(host)
            return when {
                ip != null -> ip[0] == 10 || (ip[0] == 172 && ip[1] in 16..31) ||
                    (ip[0] == 192 && ip[1] == 168) || (ip[0] == 169 && ip[1] == 254)
                // Unique local (fc00::/7) and link-local (fe80::/10) addresses.
                ':' in host -> NEARBY_IPV6.matches(host)
                // A name without a dot can only be answered by the local network.
                else -> '.' !in host || NEARBY_SUFFIXES.any(host::endsWith)
            }
        }

        fun ipv4(host: String): List<Int>? =
            host.split('.').map { it.toIntOrNull() ?: -1 }.takeIf { it.size == 4 && it.all { n -> n in 0..255 } }
    }
}
