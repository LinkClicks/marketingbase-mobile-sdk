package app.marketingbase.sdk

import java.net.URI
import java.net.URLDecoder

/** What a deep link carries: an ad click id and UTMs (SPEC.md → Attribution). */
internal object Attribution {
    val CLICK_PARAMS = listOf(
        "gclid", "gbraid", "wbraid", "fbclid", "ttclid", "msclkid", "li_fat_id", "li_click_id",
        "liclid", "epik", "pinclid", "pclid", "twclid", "sccid", "rdt_cid",
    )
    val UTM_PARAMS = listOf("utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content")
    const val LIFETIME_MS = 30L * 86_400_000L

    data class Parsed(val path: String, val query: String, val click: Map<String, String>)

    /** null when the link has no click id and no UTM: such a link changes nothing. */
    fun parse(link: String): Parsed? {
        val uri = try { URI(link.trim()) } catch (e: Exception) { return null }
        val scheme = (uri.scheme ?: "").lowercase()
        val path = if (scheme == "http" || scheme == "https") {
            uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        } else {
            // myapp://products/42 → /products/42 (the "host" is the first path segment).
            val parts = listOf(uri.rawAuthority ?: "") + (uri.rawPath ?: "").split("/")
            "/" + parts.filter { it.isNotEmpty() }.joinToString("/")
        }
        val byLower = LinkedHashMap<String, String>()
        val kept = ArrayList<String>()
        for (pair in (uri.rawQuery ?: "").split("&")) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawName = if (eq >= 0) pair.substring(0, eq) else pair
            val rawValue = if (eq >= 0) pair.substring(eq + 1) else ""
            val lower = decode(rawName).lowercase()
            if (lower !in CLICK_PARAMS && lower !in UTM_PARAMS) continue
            val value = decode(rawValue).trim()
            if (value.isEmpty() || byLower.containsKey(lower)) continue
            byLower[lower] = value.take(500)
            kept.add(pair)
        }
        val click = LinkedHashMap<String, String>()
        CLICK_PARAMS.firstOrNull { byLower.containsKey(it) }?.let {
            click["click_id"] = byLower.getValue(it)
            click["click_src"] = it
        }
        for (name in UTM_PARAMS) byLower[name]?.let { click[name] = it }
        if (click.isEmpty()) return null
        return Parsed(path, kept.joinToString("&"), click)
    }

    private fun decode(s: String): String =
        try { URLDecoder.decode(s, "UTF-8") } catch (e: Exception) { s }
}
