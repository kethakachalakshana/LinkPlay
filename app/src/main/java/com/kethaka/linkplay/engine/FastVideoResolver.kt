package com.kethaka.linkplay.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object FastVideoResolver {

    private const val BOT_UA = "Mozilla/5.0 (compatible; Discordbot/2.0; +https://discordapp.com)"
    private const val TELEGRAM_UA = "TelegramBot (like TwitterBot)"

    suspend fun resolve(rawUrl: String, platform: UrlCleaner.Platform): ExtractedStream? =
        withContext(Dispatchers.IO) {
            try {
                when (platform) {
                    UrlCleaner.Platform.TIKTOK -> resolveTikTok(rawUrl)
                    UrlCleaner.Platform.INSTAGRAM -> resolveInstagram(rawUrl)
                    UrlCleaner.Platform.FACEBOOK -> resolveFacebook(rawUrl)
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }

    private fun resolveTikTok(url: String): ExtractedStream? {
        val encoded = URLEncoder.encode(url, "UTF-8")
        val apiUrl = "https://www.tikwm.com/api/?url=$encoded&hd=1"
        val body = fetchText(apiUrl, StreamExtractor.MOBILE_CHROME_UA, timeoutMs = 4500) ?: return null
        val json = JSONObject(body)
        if (json.optInt("code", -1) != 0) return null
        val data = json.optJSONObject("data") ?: return null

        val rawVideo = data.optString("hdplay").ifBlank {
            data.optString("play").ifBlank { data.optString("wmplay") }
        }
        if (rawVideo.isBlank()) return null

        val videoUrl = if (rawVideo.startsWith("http")) rawVideo else "https://www.tikwm.com$rawVideo"
        val title = data.optString("title").ifBlank { "Now Playing" }

        return ExtractedStream(
            title = title,
            uploader = "",
            platform = UrlCleaner.Platform.TIKTOK,
            videoUrl = videoUrl,
            audioUrl = null,
            headers = mapOf("User-Agent" to StreamExtractor.MOBILE_CHROME_UA),
            originalUrl = url
        )
    }

    private fun resolveInstagram(rawUrl: String): ExtractedStream? {
        val resolved = if (rawUrl.contains("/share/")) followRedirects(rawUrl, StreamExtractor.DESKTOP_UA) else rawUrl
        val match = Regex("""instagram\.com/(reel|reels|p|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(resolved) ?: return null

        val rawType = match.groupValues[1].lowercase()
        val type = if (rawType == "reels") "reel" else rawType
        val code = match.groupValues[2]
        val canonical = "https://www.instagram.com/$type/$code/"

        // 1. Try public zero-login video mirrors (handles many login/age-gated reels too)
        val mirrors = listOf(
            "https://www.kkinstagram.com/$type/$code/" to TELEGRAM_UA,
            "https://d.ddinstagram.com/$type/$code/" to BOT_UA,
            "https://www.vxinstagram.com/$type/$code/" to TELEGRAM_UA
        )

        for ((mirrorUrl, ua) in mirrors) {
            val found = probeUrlForDirectVideo(mirrorUrl, ua, timeoutMs = 3500)
            if (!found.isNullOrBlank()) {
                return ExtractedStream(
                    title = "Now Playing",
                    uploader = "",
                    platform = UrlCleaner.Platform.INSTAGRAM,
                    videoUrl = found,
                    audioUrl = null,
                    headers = mapOf(
                        "User-Agent" to StreamExtractor.DESKTOP_UA,
                        "Referer" to mirrorUrl
                    ),
                    originalUrl = canonical
                )
            }
        }

        // 2. Try Instagram captioned embed direct JSON
        val embedUrl = "https://www.instagram.com/$type/$code/embed/captioned/"
        val html = fetchText(embedUrl, StreamExtractor.DESKTOP_UA, timeoutMs = 3800)
        if (!html.isNullOrBlank()) {
            val videoMatch = Regex(""""video_url"\s*:\s*"([^"]+)"""").find(html)
            if (videoMatch != null) {
                val decoded = unescapeJsonUrl(videoMatch.groupValues[1])
                if (decoded.startsWith("http")) {
                    return ExtractedStream(
                        title = "Now Playing",
                        uploader = "",
                        platform = UrlCleaner.Platform.INSTAGRAM,
                        videoUrl = decoded,
                        audioUrl = null,
                        headers = mapOf(
                            "User-Agent" to StreamExtractor.DESKTOP_UA,
                            "Referer" to "https://www.instagram.com/"
                        ),
                        originalUrl = canonical
                    )
                }
            }
        }

        return null
    }

    private fun resolveFacebook(rawUrl: String): ExtractedStream? {
        val resolved = followRedirects(rawUrl, StreamExtractor.DESKTOP_UA)
        val html = fetchText(
            resolved,
            StreamExtractor.DESKTOP_UA,
            timeoutMs = 4000,
            extraHeaders = mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "en-US,en;q=0.9",
                "Sec-Fetch-Mode" to "navigate"
            )
        ) ?: return null

        val patterns = listOf(
            Regex(""""browser_native_hd_url"\s*:\s*"([^"]+)""""),
            Regex(""""playable_url_quality_hd"\s*:\s*"([^"]+)""""),
            Regex(""""browser_native_sd_url"\s*:\s*"([^"]+)""""),
            Regex(""""playable_url"\s*:\s*"([^"]+)"""")
        )

        for (regex in patterns) {
            val m = regex.find(html) ?: continue
            val candidate = unescapeJsonUrl(m.groupValues[1])
            if (candidate.startsWith("http") && !candidate.contains(".m4a")) {
                return ExtractedStream(
                    title = "Now Playing",
                    uploader = "",
                    platform = UrlCleaner.Platform.FACEBOOK,
                    videoUrl = candidate,
                    audioUrl = null,
                    headers = mapOf(
                        "User-Agent" to StreamExtractor.DESKTOP_UA,
                        "Referer" to "https://www.facebook.com/"
                    ),
                    originalUrl = resolved
                )
            }
        }

        val og = extractOgVideo(html, resolved)
        if (!og.isNullOrBlank()) {
            return ExtractedStream(
                title = "Now Playing",
                uploader = "",
                platform = UrlCleaner.Platform.FACEBOOK,
                videoUrl = og,
                audioUrl = null,
                headers = mapOf("User-Agent" to StreamExtractor.DESKTOP_UA),
                originalUrl = resolved
            )
        }
        return null
    }

    private fun probeUrlForDirectVideo(startUrl: String, userAgent: String, timeoutMs: Int): String? {
        return try {
            var current = startUrl
            for (step in 0 until 4) {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,video/mp4,*/*;q=0.8")
                }
                val code = conn.responseCode
                val contentType = (conn.contentType ?: "").lowercase()
                val location = conn.getHeaderField("Location")

                if (contentType.startsWith("video/")) {
                    conn.disconnect()
                    return current
                }
                if (code in 300..399 && !location.isNullOrBlank()) {
                    conn.disconnect()
                    val next = if (location.startsWith("http")) location else URL(URL(current), location).toString()
                    if (next.lowercase().contains(".mp4") && !next.lowercase().contains(".m4a")) {
                        return next
                    }
                    current = next
                    continue
                }
                if (code in 200..299) {
                    val body = readLimitedBody(conn)
                    conn.disconnect()
                    return extractOgVideo(body, current)
                }
                conn.disconnect()
                return null
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractOgVideo(html: String, baseUrl: String): String? {
        val metaPatterns = listOf(
            Regex("""<meta[^>]+property=["']og:video:secure_url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video:secure_url["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+property=["']og:video["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+name=["']twitter:player:stream["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<source[^>]+src=["']([^"']+)["'][^>]+type=["']video/mp4["']""", RegexOption.IGNORE_CASE),
            Regex("""<video[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        )
        for (regex in metaPatterns) {
            val match = regex.find(html) ?: continue
            val raw = match.groupValues[1].replace("&amp;", "&").trim()
            if (raw.isBlank() || raw.startsWith("blob:") || raw.startsWith("data:")) continue
            val resolved = if (raw.startsWith("http")) raw else {
                try {
                    URL(URL(baseUrl), raw).toString()
                } catch (_: Exception) {
                    continue
                }
            }
            if (!resolved.lowercase().contains(".m4a")) {
                return resolved
            }
        }
        return null
    }

    private fun followRedirects(url: String, userAgent: String): String {
        return try {
            var current = url
            for (step in 0 until 4) {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 2500
                    readTimeout = 2500
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", userAgent)
                }
                val code = conn.responseCode
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (code in 300..399 && !location.isNullOrBlank()) {
                    current = if (location.startsWith("http")) location else URL(URL(current), location).toString()
                } else {
                    return UrlCleaner.cleanUrl(current)
                }
            }
            UrlCleaner.cleanUrl(current)
        } catch (_: Exception) {
            url
        }
    }

    private fun fetchText(
        url: String,
        userAgent: String,
        timeoutMs: Int,
        extraHeaders: Map<String, String> = emptyMap()
    ): String? {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", userAgent)
                extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                return null
            }
            val body = readLimitedBody(conn)
            conn.disconnect()
            body
        } catch (_: Exception) {
            null
        }
    }

    private fun readLimitedBody(conn: HttpURLConnection): String {
        val sb = StringBuilder()
        BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
            val buf = CharArray(8192)
            var total = 0
            while (total < 512_000) {
                val read = reader.read(buf)
                if (read <= 0) break
                sb.append(buf, 0, read)
                total += read
            }
        }
        return sb.toString()
    }

    private fun unescapeJsonUrl(raw: String): String {
        return try {
            JSONObject("{\"u\":\"$raw\"}").getString("u").replace("&amp;", "&")
        } catch (_: Exception) {
            raw.replace("\\/", "/")
                .replace("\\u0026", "&")
                .replace("\\u0025", "%")
                .replace("&amp;", "&")
        }
    }
}