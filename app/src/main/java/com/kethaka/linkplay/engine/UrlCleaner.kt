package com.kethaka.linkplay.engine

import android.net.Uri

object UrlCleaner {

    enum class Platform(val displayName: String) {
        FACEBOOK("Facebook"),
        INSTAGRAM("Instagram"),
        TIKTOK("TikTok"),
        OTHER("Web Video")
    }

    private val urlRegex = Regex("https?://[^\\s<>\"']+", RegexOption.IGNORE_CASE)

    private val trackingParams = setOf(
        "igsh", "igshid", "mibextid", "rdid", "share_url", "fbclid",
        "is_from_webapp", "sender_device", "_r", "_t", "si", "ref",
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content"
    )

    fun extractFirstUrl(rawInput: String?): String? {
        if (rawInput.isNullOrBlank()) return null
        val match = urlRegex.find(rawInput.trim())?.value ?: return null
        return match.trimEnd('.', ',', '!', '?', ')', ']', ';', '"', '\'')
    }

    fun cleanUrl(url: String): String {
        return try {
            val uri = Uri.parse(url)
            val host = uri.host?.lowercase() ?: return url
            val queryNames = uri.queryParameterNames
            if (queryNames.isEmpty()) return url

            val builder = uri.buildUpon().clearQuery()
            for (name in queryNames) {
                val lower = name.lowercase()
                if (lower !in trackingParams && !lower.startsWith("utm_")) {
                    uri.getQueryParameter(name)?.let { value ->
                        builder.appendQueryParameter(name, value)
                    }
                }
            }
            if (host.contains("fb.watch") || host.contains("vt.tiktok") || host.contains("vm.tiktok")) {
                uri.buildUpon().clearQuery().build().toString()
            } else {
                builder.build().toString()
            }
        } catch (_: Exception) {
            url
        }
    }

    fun detectPlatform(url: String): Platform {
        val host = Uri.parse(url).host?.lowercase() ?: return Platform.OTHER
        return when {
            host.contains("facebook.com") || host.contains("fb.watch") -> Platform.FACEBOOK
            host.contains("instagram.com") -> Platform.INSTAGRAM
            host.contains("tiktok.com") -> Platform.TIKTOK
            else -> Platform.OTHER
        }
    }
}