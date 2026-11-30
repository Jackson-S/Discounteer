package com.discounteer.engage

import com.discounteer.extract.LinkClassifier
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Email content is untrusted: a link or pixel could point at a router admin page or another container.
 * Unless explicitly allowed, only public internet addresses may be fetched.
 */
class UrlGuard(private val allowPrivate: Boolean, private val resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }) {
    fun check(uri: URI): String? {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return "unsupported scheme"
        val host = uri.host ?: return "missing host"
        if (allowPrivate) return null
        if (host.equals("localhost", true) || host.endsWith(".local", true) || host.endsWith(".internal", true)) return "private host"
        val addrs = runCatching { resolver(host) }.getOrElse { return "dns failure" }
        if (addrs.isEmpty()) return "dns failure"
        if (addrs.any { isPrivate(it) }) return "private address"
        return null
    }

    companion object {
        fun isPrivate(a: InetAddress): Boolean {
            if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return true
            val b = a.address
            return when (a) {
                is Inet4Address -> {
                    val b0 = b[0].toInt() and 0xff
                    val b1 = b[1].toInt() and 0xff
                    b0 == 0 || (b0 == 100 && b1 in 64..127) || (b0 == 192 && b1 == 0 && (b[2].toInt() and 0xff) == 0) ||
                        (b0 == 198 && (b1 == 18 || b1 == 19)) || b0 >= 240
                }
                is Inet6Address -> {
                    val b0 = b[0].toInt() and 0xff
                    (b0 and 0xfe) == 0xfc || // fc00::/7 unique local
                        (b.take(10).all { it.toInt() == 0 } && (b[10].toInt() and 0xff) == 0xff && (b[11].toInt() and 0xff) == 0xff &&
                            isPrivate(InetAddress.getByAddress(b.copyOfRange(12, 16)))) // IPv4-mapped
                }
                else -> true
            }
        }
    }
}

data class FetchResult(val ok: Boolean, val status: Int?, val finalUrl: String?, val hops: Int, val note: String)

/** Fetches URLs like a browser would, following redirects manually so every hop is vetted. */
class Fetcher(
    private val guard: UrlGuard,
    private val http: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10))
        .build(),
) {
    companion object {
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MAX_BODY = 256 * 1024
        const val MAX_HOPS = 8
    }

    fun get(url: String, image: Boolean, vetRedirects: Boolean = true): FetchResult {
        var current = runCatching { URI(url.trim().replace(" ", "%20")) }.getOrElse { return FetchResult(false, null, null, 0, "invalid url") }
        for (hop in 0..MAX_HOPS) {
            guard.check(current)?.let { return FetchResult(false, null, current.toString(), hop, "blocked: $it") }
            if (hop > 0 && vetRedirects && LinkClassifier.isUnsafeUrl(current.toString())) {
                return FetchResult(false, null, current.toString(), hop, "stopped: redirect led to an unsubscribe/account URL")
            }
            val req = HttpRequest.newBuilder(current)
                .timeout(Duration.ofSeconds(20))
                .header("User-Agent", USER_AGENT)
                .header("Accept", if (image) "image/avif,image/webp,image/apng,image/*,*/*;q=0.8" else "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .GET().build()
            val res = try {
                http.send(req, HttpResponse.BodyHandlers.ofInputStream())
            } catch (e: Exception) {
                return FetchResult(false, null, current.toString(), hop, "error: ${e.message ?: e::class.simpleName}")
            }
            res.body().use { drain(it) }
            val status = res.statusCode()
            if (status in 300..399) {
                val loc = res.headers().firstValue("location").orElse(null)
                    ?: return FetchResult(false, status, current.toString(), hop, "redirect without location")
                current = runCatching { current.resolve(loc.trim().replace(" ", "%20")) }.getOrElse {
                    return FetchResult(false, status, current.toString(), hop, "bad redirect")
                }
                continue
            }
            return FetchResult(status in 200..299, status, current.toString(), hop, "HTTP $status")
        }
        return FetchResult(false, null, current.toString(), MAX_HOPS, "too many redirects")
    }

    private fun drain(input: InputStream) {
        val buf = ByteArray(8192)
        var total = 0
        while (total < MAX_BODY) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
        }
    }
}
