package com.kethaka.linkplay.engine

import android.content.Context
import com.kethaka.linkplay.LinkPlayApp
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class VideoQuality(
    val id: String,
    val label: String,
    val formatSelector: String
) {
    DATA_SAVER(
        id = "data_saver",
        label = "Data Saver (480p)",
        formatSelector = "best[height<=480][vcodec!=none][acodec!=none]/bestvideo[height<=480][ext=mp4]+bestaudio[ext=m4a]/best[height<=480]/best"
    ),
    AUTO(
        id = "auto",
        label = "Auto (720p)",
        formatSelector = "best[height<=720][vcodec!=none][acodec!=none]/bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best[height<=720]/best"
    ),
    BEST_HD(
        id = "best_hd",
        label = "Best HD",
        formatSelector = "bestvideo[ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/bestvideo+bestaudio/best"
    );

    companion object {
        fun fromId(id: String?): VideoQuality = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

data class ExtractedStream(
    val title: String,
    val uploader: String,
    val platform: UrlCleaner.Platform,
    val videoUrl: String,
    val audioUrl: String?,
    val headers: Map<String, String>,
    val originalUrl: String
)

object StreamExtractor {

    suspend fun extract(
        context: Context,
        rawUrl: String,
        quality: VideoQuality
    ): Result<ExtractedStream> = withContext(Dispatchers.IO) {
        val initResult = LinkPlayApp.ensureEngineReady(context)
        if (initResult.isFailure) {
            return@withContext Result.failure(
                Exception("Engine failed to start: ${initResult.exceptionOrNull()?.message ?: "Unknown error"}")
            )
        }

        val cleanedUrl = UrlCleaner.cleanUrl(rawUrl)
        val platform = UrlCleaner.detectPlatform(cleanedUrl)

        runCatching {
            val request = YoutubeDLRequest(cleanedUrl).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--socket-timeout", "15")
                addOption("-f", quality.formatSelector)
            }

            val response = YoutubeDL.getInstance().execute(request)
            val rawOut = response.out.trim()
            val jsonStart = rawOut.indexOf('{')
            if (jsonStart == -1) {
                throw Exception(mapFriendlyError(response.err, platform))
            }

            val rootJson = JSONObject(rawOut.substring(jsonStart))
            val targetJson = resolveTargetEntry(rootJson)

            val title = targetJson.optString("title")
                .ifBlank { rootJson.optString("title") }
                .ifBlank { "${platform.displayName} Video" }

            val uploader = targetJson.optString("uploader")
                .ifBlank { targetJson.optString("channel") }
                .ifBlank { platform.displayName }

            val headers = mutableMapOf<String, String>()
            collectHeaders(rootJson, headers)
            collectHeaders(targetJson, headers)

            var videoUrl: String? = null
            var audioUrl: String? = null

            val reqFormats = targetJson.optJSONArray("requested_formats")
            if (reqFormats != null && reqFormats.length() > 0) {
                for (i in 0 until reqFormats.length()) {
                    val fmt = reqFormats.optJSONObject(i) ?: continue
                    val fmtUrl = fmt.optString("url")
                    if (fmtUrl.isBlank()) continue
                    collectHeaders(fmt, headers)

                    val vcodec = fmt.optString("vcodec", "none")
                    val acodec = fmt.optString("acodec", "none")
                    if (vcodec != "none" && videoUrl == null) {
                        videoUrl = fmtUrl
                    } else if (acodec != "none" && audioUrl == null) {
                        audioUrl = fmtUrl
                    }
                }
            }

            if (videoUrl == null) {
                videoUrl = targetJson.optString("url").takeIf { it.isNotBlank() }
            }

            if (videoUrl == null) {
                val formats = targetJson.optJSONArray("formats")
                videoUrl = pickFallbackFormat(formats, headers)
            }

            val finalVideoUrl = videoUrl
                ?: throw Exception("No playable stream found. This post might be a photo or private.")

            ExtractedStream(
                title = title,
                uploader = uploader,
                platform = platform,
                videoUrl = finalVideoUrl,
                audioUrl = audioUrl?.takeIf { it != finalVideoUrl },
                headers = headers,
                originalUrl = cleanedUrl
            )
        }.recoverCatching { err ->
            throw Exception(mapFriendlyError(err.message ?: "", platform))
        }
    }

    suspend fun updateEngine(context: Context): Result<String> = withContext(Dispatchers.IO) {
        val initResult = LinkPlayApp.ensureEngineReady(context)
        if (initResult.isFailure) {
            return@withContext Result.failure(
                Exception("Engine init failed: ${initResult.exceptionOrNull()?.message}")
            )
        }
        runCatching {
            val status = YoutubeDL.getInstance().updateYoutubeDL(context.applicationContext)
            val version = YoutubeDL.getInstance().version(context.applicationContext) ?: "latest"
            when (status) {
                YoutubeDL.UpdateStatus.DONE -> "Engine updated to $version"
                YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "Engine is already up to date ($version)"
                else -> "Engine check finished ($version)"
            }
        }
    }

    fun getEngineVersion(context: Context): String {
        return try {
            YoutubeDL.getInstance().version(context.applicationContext) ?: "Bundled"
        } catch (_: Exception) {
            "Bundled"
        }
    }

    private fun resolveTargetEntry(root: JSONObject): JSONObject {
        val entries = root.optJSONArray("entries")
        if (entries != null && entries.length() > 0) {
            for (i in 0 until entries.length()) {
                val entry = entries.optJSONObject(i) ?: continue
                if (entry.has("url") || entry.has("requested_formats") || entry.has("formats")) {
                    return entry
                }
            }
        }
        return root
    }

    private fun collectHeaders(obj: JSONObject, target: MutableMap<String, String>) {
        val httpHeaders = obj.optJSONObject("http_headers")
        if (httpHeaders != null) {
            val keys = httpHeaders.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = httpHeaders.optString(key)
                if (value.isNotBlank()) target[key] = value
            }
        }
        val cookies = obj.optString("cookies")
        if (cookies.isNotBlank() && !target.containsKey("Cookie")) {
            target["Cookie"] = cookies
        }
    }

    private fun pickFallbackFormat(formats: JSONArray?, headers: MutableMap<String, String>): String? {
        if (formats == null) return null
        for (i in formats.length() - 1 downTo 0) {
            val fmt = formats.optJSONObject(i) ?: continue
            val url = fmt.optString("url")
            val vcodec = fmt.optString("vcodec", "none")
            val acodec = fmt.optString("acodec", "none")
            if (url.isNotBlank() && vcodec != "none" && acodec != "none") {
                collectHeaders(fmt, headers)
                return url
            }
        }
        return null
    }

    private fun mapFriendlyError(raw: String, platform: UrlCleaner.Platform): String {
        val msg = raw.lowercase()
        return when {
            msg.contains("private") || msg.contains("login") || msg.contains("sign in") || msg.contains("cookies") ->
                "This ${platform.displayName} video is private or requires login. Only public videos can be played without an account."
            msg.contains("unavailable") || msg.contains("not found") || msg.contains("404") ->
                "This video is unavailable or has been removed."
            msg.contains("rate-limit") || msg.contains("429") || msg.contains("too many requests") ->
                "${platform.displayName} temporarily rate-limited this connection. Try again in a minute or tap 'Update Engine'."
            msg.contains("unable to resolve") || msg.contains("timed out") || msg.contains("network") ->
                "Network error. Please check your internet connection and retry."
            else ->
                raw.lines().firstOrNull { it.contains("ERROR:", ignoreCase = true) }
                    ?.replace("ERROR:", "", ignoreCase = true)
                    ?.trim()
                    ?: raw.ifBlank { "Couldn't load this video. Try updating the engine or opening in browser." }
        }
    }
}