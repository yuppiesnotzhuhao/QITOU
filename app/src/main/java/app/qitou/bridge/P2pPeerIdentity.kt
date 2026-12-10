package app.qitou.bridge

import java.util.Locale

internal object P2pPeerIdentity {
    private val format = Regex("([0-9a-f]{2}:){5}[0-9a-f]{2}")

    fun address(value: String?): String? = value?.trim()?.lowercase(Locale.ROOT)?.takeIf {
        format.matches(it) && it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00" &&
            it != "ff:ff:ff:ff:ff:ff"
    }

    fun matches(expectedAddress: String?, actualAddress: String?, nameMatches: Boolean): Boolean =
        address(expectedAddress)?.let { it == address(actualAddress) } ?: nameMatches
}
