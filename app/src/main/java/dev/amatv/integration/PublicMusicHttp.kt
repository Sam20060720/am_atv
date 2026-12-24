package dev.amatv.integration

import okhttp3.Call
import okhttp3.Request
import java.io.IOException
import java.net.URI

/** A public page body and the storefront whose path actually served it. */
internal data class PublicMusicHtml(val body: String, val storefront: String)

/** Anonymous reads share cancellation, bounded workers and one redirect/full-body deadline. */
internal suspend fun fetchPublicMusicHtml(
    address: String,
    language: String,
    maxResponseBytes: Int = 4 * 1024 * 1024,
    maxRequests: Int = 4,
    calls: Call.Factory = catalogHttpClient,
): String = fetchPublicMusicPage(address, language, maxResponseBytes, maxRequests, calls).body

/**
 * music.apple.com chooses the served storefront from the visitor's network
 * region (for example /tr/new → /cn/new on a mainland China connection), not
 * from the account. It redirects either to the same page (/tr/new → /cn/new) or
 * only to that region's root (/tr/new → /cn), dropping the page. With
 * [followRegionalRedirect], one redirect may move the requested page to another
 * storefront in either form; the caller then validates the page against the
 * storefront that actually served it.
 */
internal suspend fun fetchPublicMusicPage(
    address: String,
    language: String,
    maxResponseBytes: Int = 4 * 1024 * 1024,
    maxRequests: Int = 4,
    calls: Call.Factory = catalogHttpClient,
    followRegionalRedirect: Boolean = false,
): PublicMusicHtml = withCatalogRequestDeadline {
    var uri = URI(address)
    val requested = uri.publicStorefront() ?: throw IOException("Invalid public storefront")
    var country = requested
    repeat(maxRequests) {
        require(uri.scheme == "https" && uri.host == "music.apple.com" && uri.port == -1 &&
            uri.rawUserInfo == null && uri.fragment == null && uri.path.startsWith("/$country/"))
        val reply = CatalogHttpTransport(calls).execute(Request.Builder().url(uri.toString())
            .header("Accept", "text/html").header("Accept-Language", language).get().build(), maxResponseBytes)
        if (reply.status in setOf(301, 302, 303, 307, 308)) {
            val next = uri.resolve(reply.location ?: throw IOException("Missing public redirect"))
            val nextCountry = next.publicStorefront()
            val page = uri.path.removePrefix("/$country")
            val nextPage = nextCountry?.let { next.path.removePrefix("/$it") }
            uri = if (followRegionalRedirect && country == requested && nextCountry != null &&
                nextCountry != country && (nextPage == page || nextPage.isNullOrEmpty() || nextPage == "/")) {
                country = nextCountry
                // Keep the redirect's own origin, so the check above still rejects a foreign host.
                if (nextPage == page) next else next.resolve("/$nextCountry$page")
            } else next
        } else {
            if (reply.status != 200) throw IOException("Public page HTTP ${reply.status}")
            return@withCatalogRequestDeadline PublicMusicHtml(reply.body, country)
        }
    }
    throw IOException("Too many public redirects")
}

private fun URI.publicStorefront(): String? =
    path?.split('/')?.getOrNull(1)?.takeIf { it.matches(Regex("[a-z]{2}")) }
