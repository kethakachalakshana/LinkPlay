package com.kethaka.linkplay

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.ui.PlayerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.kethaka.linkplay.engine.ExtractedStream
import com.kethaka.linkplay.engine.FastVideoResolver
import com.kethaka.linkplay.engine.StreamExtractor
import com.kethaka.linkplay.engine.UrlCleaner
import com.kethaka.linkplay.engine.VideoQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class PlayerActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var topOverlay: LinearLayout
    private lateinit var btnBack: ImageButton
    private lateinit var tvPlatformBadge: TextView
    private lateinit var tvVideoTitle: TextView
    private lateinit var btnPip: ImageButton
    private lateinit var btnOpenBrowserTop: ImageButton

    private lateinit var webViewContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var webFullscreenContainer: FrameLayout

    private lateinit var loadingOverlay: LinearLayout
    private lateinit var tvLoadingPercent: TextView
    private lateinit var loadingProgressBar: LinearProgressIndicator
    private lateinit var tvLoadingStatus: TextView

    private lateinit var errorContainer: FrameLayout
    private lateinit var tvErrorTitle: TextView
    private lateinit var tvErrorMessage: TextView
    private lateinit var btnRetry: MaterialButton
    private lateinit var btnUpdateEngineError: MaterialButton
    private lateinit var btnOpenBrowserError: MaterialButton

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var fastResolveJob: Job? = null
    private var ytdlpJob: Job? = null
    private var webStarterJob: Job? = null
    private var progressTickerJob: Job? = null
    private var revealTimeoutJob: Job? = null
    private var igEmbedFallbackJob: Job? = null

    private var exoPlayer: ExoPlayer? = null
    private var webInitialized = false
    private var isWebStarted = false
    private var isWebMode = false
    private var isNativePlaying = false
    private var isVideoRevealed = false

    private var currentPercent = 0
    private var sniffedStreamUrl: String? = null
    private val failedNativeUrls = mutableSetOf<String>()
    private var triedInstagramEmbed = false
    private var triedInstagramCanonicalFallback = false
    private var isInstagramEmbedPage = false
    private var webFullscreenView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var currentUrl: String = ""
    private var currentPlatform: UrlCleaner.Platform = UrlCleaner.Platform.FACEBOOK

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        bindViews()
        setupListeners()
        setupBackNavigation()

        val incoming = intent.getStringExtra(EXTRA_VIDEO_URL)
            ?: intent.dataString
            ?: intent.getStringExtra(Intent.EXTRA_TEXT)?.let { extractFirstUrl(it) }

        if (incoming.isNullOrBlank()) {
            showError("Invalid Link", "No supported video URL was provided.")
            return
        }

        val cleaned = UrlCleaner.cleanUrl(incoming)
        currentPlatform = UrlCleaner.detectPlatform(cleaned)
        currentUrl = if (currentPlatform == UrlCleaner.Platform.INSTAGRAM) {
            cleanInstagramCanonicalUrl(cleaned)
        } else {
            cleaned
        }

        tvPlatformBadge.text = "LinkPlay"
        tvVideoTitle.text = "Loading..."

        startFastPlayback(currentUrl)
    }

    private fun bindViews() {
        playerView = findViewById(R.id.playerView)
        topOverlay = findViewById(R.id.topOverlay)
        btnBack = findViewById(R.id.btnBack)
        tvPlatformBadge = findViewById(R.id.tvPlatformBadge)
        tvVideoTitle = findViewById(R.id.tvVideoTitle)
        btnPip = findViewById(R.id.btnPip)
        btnOpenBrowserTop = findViewById(R.id.btnOpenBrowserTop)

        webViewContainer = findViewById(R.id.webViewContainer)
        webView = findViewById(R.id.webView)
        webFullscreenContainer = findViewById(R.id.webFullscreenContainer)

        loadingOverlay = findViewById(R.id.loadingOverlay)
        tvLoadingPercent = findViewById(R.id.tvLoadingPercent)
        loadingProgressBar = findViewById(R.id.loadingProgressBar)
        tvLoadingStatus = findViewById(R.id.tvLoadingStatus)

        errorContainer = findViewById(R.id.errorContainer)
        tvErrorTitle = findViewById(R.id.tvErrorTitle)
        tvErrorMessage = findViewById(R.id.tvErrorMessage)
        btnRetry = findViewById(R.id.btnRetry)
        btnUpdateEngineError = findViewById(R.id.btnUpdateEngineError)
        btnOpenBrowserError = findViewById(R.id.btnOpenBrowserError)
    }

    private fun setupListeners() {
        btnBack.setOnClickListener { handleBackNavigation() }
        btnPip.setOnClickListener { enterPipIfSupported() }
        btnOpenBrowserTop.setOnClickListener { openInExternalBrowser(currentUrl) }

        btnRetry.setOnClickListener {
            failedNativeUrls.clear()
            startFastPlayback(currentUrl)
        }
        btnOpenBrowserError.setOnClickListener { openInExternalBrowser(currentUrl) }
        btnUpdateEngineError.setOnClickListener {
            btnUpdateEngineError.isEnabled = false
            btnUpdateEngineError.text = "Updating..."
            activityScope.launch {
                val result = StreamExtractor.updateEngine(this@PlayerActivity)
                btnUpdateEngineError.isEnabled = true
                btnUpdateEngineError.text = "Update Engine"
                val msg = result.getOrElse { "Update failed: ${it.message}" }
                Toast.makeText(this@PlayerActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        })
    }

    private fun handleBackNavigation() {
        if (webFullscreenView != null) {
            exitWebFullscreen()
            return
        }
        finish()
    }

    private fun cancelAllJobs() {
        fastResolveJob?.cancel()
        ytdlpJob?.cancel()
        webStarterJob?.cancel()
        progressTickerJob?.cancel()
        revealTimeoutJob?.cancel()
        igEmbedFallbackJob?.cancel()
    }

    private fun startLoadingCurtain() {
        isVideoRevealed = false
        currentPercent = 6

        errorContainer.visibility = View.GONE
        loadingOverlay.animate().cancel()
        loadingOverlay.alpha = 1f
        loadingOverlay.visibility = View.VISIBLE
        topOverlay.visibility = View.VISIBLE
        updateProgressUi(6, "Connecting...")

        progressTickerJob?.cancel()
        progressTickerJob = activityScope.launch {
            while (!isVideoRevealed && currentPercent < 93) {
                delay(120)
                val step = when {
                    currentPercent < 40 -> 5
                    currentPercent < 70 -> 3
                    else -> 1
                }
                val next = (currentPercent + step).coerceAtMost(93)
                val status = when {
                    next < 35 -> "Connecting..."
                    next < 68 -> "Finding video stream..."
                    next < 86 -> "Preparing player..."
                    else -> "Buffering..."
                }
                updateProgressUi(next, status)
            }
        }

        revealTimeoutJob?.cancel()
        revealTimeoutJob = activityScope.launch {
            delay(11000)
            if (!isVideoRevealed && !isFinishing && !isDestroyed) {
                if (isWebMode) {
                    injectPureVideoMode(webView, forceIsolate = true)
                    delay(400)
                    if (!isVideoRevealed) {
                        showError(
                            "Restricted Video",
                            "This video is locked by the platform and cannot be played without an account."
                        )
                    }
                } else {
                    showError(
                        "Couldn't Play Video",
                        "Timed out while loading this link. Check your internet connection and tap Retry."
                    )
                }
            }
        }
    }

    private fun updateProgressUi(percent: Int, status: String? = null) {
        if (percent > currentPercent) {
            currentPercent = percent.coerceIn(0, 100)
        }
        tvLoadingPercent.text = "$currentPercent%"
        loadingProgressBar.setProgressCompat(currentPercent, true)
        if (status != null) {
            tvLoadingStatus.text = status
        }
    }

    private fun finishLoadingAndReveal(isNative: Boolean) {
        if (isVideoRevealed || isFinishing || isDestroyed) return
        isVideoRevealed = true
        progressTickerJob?.cancel()
        revealTimeoutJob?.cancel()
        igEmbedFallbackJob?.cancel()
        webStarterJob?.cancel()

        errorContainer.visibility = View.GONE
        if (isNative) {
            webViewContainer.visibility = View.GONE
            playerView.visibility = View.VISIBLE
        } else {
            playerView.visibility = View.GONE
            webViewContainer.visibility = View.VISIBLE
        }

        updateProgressUi(100, "Ready")
        if (tvVideoTitle.text == "Loading...") {
            tvVideoTitle.text = "Now Playing"
        }

        loadingOverlay.animate()
            .alpha(0f)
            .setDuration(180)
            .withEndAction {
                loadingOverlay.visibility = View.GONE
                loadingOverlay.alpha = 1f
            }
            .start()
    }

    /**
     * 3-Way Zero-Login Fast Race:
     * 1) FastVideoResolver (TikTok API / IG public mirrors & embed / FB HTML) -> wins in 1-2s!
     * 2) yt-dlp parallel extraction
     * 3) Stealth background WebView + MP4 sniffer + pure-video DOM isolator
     */
    private fun startFastPlayback(url: String) {
        cancelAllJobs()
        releasePlayer()
        stopWebView()

        isNativePlaying = false
        isWebMode = false
        isWebStarted = false
        sniffedStreamUrl = null
        triedInstagramEmbed = false
        triedInstagramCanonicalFallback = false
        isInstagramEmbedPage = false

        tvPlatformBadge.text = "LinkPlay"
        tvVideoTitle.text = "Loading..."
        startLoadingCurtain()

        val prefs = getSharedPreferences("linkplay_prefs", Context.MODE_PRIVATE)
        val quality = VideoQuality.fromId(prefs.getString("video_quality", VideoQuality.AUTO.id))

        // Racer 1: Ultra-fast direct & zero-login mirror resolver (1-2 seconds)
        fastResolveJob = activityScope.launch {
            val stream = FastVideoResolver.resolve(url, currentPlatform)
            if (stream != null && !isNativePlaying && !isFinishing && !isDestroyed) {
                updateProgressUi(82, "Starting video...")
                playStream(stream)
            } else if (!isNativePlaying && !isWebStarted && !isFinishing) {
                launchStealthWebFallback(url)
            }
        }

        // Racer 2: Parallel yt-dlp extraction
        ytdlpJob = activityScope.launch {
            val result = StreamExtractor.extract(this@PlayerActivity, url, quality)
            result.onSuccess { stream ->
                if (!isNativePlaying && !isFinishing && !isDestroyed) {
                    updateProgressUi(84, "Starting video...")
                    playStream(stream)
                }
            }
        }

        // Racer 3: Safety timer starts stealth WebView if fast resolver takes > 1.8s
        webStarterJob = activityScope.launch {
            delay(1800)
            if (!isNativePlaying && !isWebStarted && !isFinishing && !isDestroyed) {
                launchStealthWebFallback(url)
            }
        }
    }

    private fun launchStealthWebFallback(url: String) {
        if (isWebStarted || isNativePlaying || isFinishing || isDestroyed) return
        isWebStarted = true

        val initialWebUrl = if (currentPlatform == UrlCleaner.Platform.INSTAGRAM) {
            val embed = extractInstagramEmbedUrl(url)
            if (embed != null) {
                triedInstagramEmbed = true
                isInstagramEmbedPage = true
                embed
            } else {
                url
            }
        } else {
            url
        }

        loadWebViewSilently(initialWebUrl)

        if (isInstagramEmbedPage) {
            igEmbedFallbackJob?.cancel()
            igEmbedFallbackJob = activityScope.launch {
                delay(3200)
                if (!isVideoRevealed && !isNativePlaying && isInstagramEmbedPage && !triedInstagramCanonicalFallback) {
                    switchInstagramToCanonical()
                }
            }
        }
    }

    private fun switchInstagramToCanonical() {
        if (triedInstagramCanonicalFallback || isNativePlaying) return
        triedInstagramCanonicalFallback = true
        isInstagramEmbedPage = false
        webView.settings.userAgentString = StreamExtractor.DESKTOP_UA
        webView.loadUrl(cleanInstagramCanonicalUrl(currentUrl))
    }

    @OptIn(UnstableApi::class)
    private fun playDirectVideoUrl(directUrl: String, referer: String) {
        if (isNativePlaying || isFinishing || isDestroyed) return
        if (directUrl in failedNativeUrls) return
        val ua = if (currentPlatform == UrlCleaner.Platform.INSTAGRAM) {
            StreamExtractor.DESKTOP_UA
        } else {
            StreamExtractor.MOBILE_CHROME_UA
        }
        val headers = mutableMapOf(
            "User-Agent" to ua,
            "Referer" to referer
        )
        val cookie = CookieManager.getInstance().getCookie(referer)
        if (!cookie.isNullOrBlank()) {
            headers["Cookie"] = cookie
        }
        updateProgressUi(86, "Starting video...")
        playStream(
            ExtractedStream(
                title = "Now Playing",
                uploader = "",
                platform = currentPlatform,
                videoUrl = directUrl,
                audioUrl = null,
                headers = headers,
                originalUrl = currentUrl
            )
        )
    }

    @OptIn(UnstableApi::class)
    private fun playStream(stream: ExtractedStream) {
        fastResolveJob?.cancel()
        ytdlpJob?.cancel()
        webStarterJob?.cancel()
        igEmbedFallbackJob?.cancel()
        releasePlayer()
        stopWebView()

        isWebMode = false
        isNativePlaying = true
        currentPlatform = stream.platform

        errorContainer.visibility = View.GONE
        webViewContainer.visibility = View.GONE
        playerView.visibility = View.VISIBLE

        tvPlatformBadge.text = "LinkPlay"
        tvVideoTitle.text = sanitizeTitle(stream.title)

        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10000)
            .setReadTimeoutMs(14000)
            .setDefaultRequestProperties(stream.headers)

        val userAgent = stream.headers["User-Agent"] ?: stream.headers["user-agent"]
        if (!userAgent.isNullOrBlank()) {
            dataSourceFactory.setUserAgent(userAgent)
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        val videoSource = mediaSourceFactory.createMediaSource(MediaItem.fromUri(stream.videoUrl))
        val finalSource = if (!stream.audioUrl.isNullOrBlank()) {
            val audioSource = mediaSourceFactory.createMediaSource(MediaItem.fromUri(stream.audioUrl))
            MergingMediaSource(videoSource, audioSource)
        } else {
            videoSource
        }

        // Ultra-fast 0.5s start buffer
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15000, 30000, 500, 1000)
            .build()

        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                if (isVideoRevealed && isNativePlaying) {
                    topOverlay.visibility = visibility
                }
            }
        )

        exoPlayer = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .build()
            .also { player ->
                playerView.player = player
                player.setMediaSource(finalSource)
                player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            finishLoadingAndReveal(isNative = true)
                        }
                    }

                    override fun onRenderedFirstFrame() {
                        finishLoadingAndReveal(isNative = true)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        failedNativeUrls.add(stream.videoUrl)
                        isNativePlaying = false
                        if (!isWebStarted) {
                            launchStealthWebFallback(currentUrl)
                        }
                    }
                })
                player.prepare()
                player.playWhenReady = true
            }
    }

    inner class WebVideoBridge {
        @JavascriptInterface
        fun onVideoUrlFound(rawUrl: String?) {
            val url = rawUrl?.trim() ?: return
            if (!url.startsWith("http") || url.contains(".m4a")) return
            if (url in failedNativeUrls) return
            runOnUiThread {
                if (!isNativePlaying && !isFinishing && !isDestroyed) {
                    sniffedStreamUrl = url
                    playDirectVideoUrl(url, currentUrl)
                }
            }
        }

        @JavascriptInterface
        fun onWebVideoReady() {
            runOnUiThread {
                if (isWebMode && !isNativePlaying && !isVideoRevealed) {
                    finishLoadingAndReveal(isNative = false)
                }
            }
        }

        @JavascriptInterface
        fun onInstagramEmbedUnavailable() {
            runOnUiThread {
                if (isWebMode && !isNativePlaying && isInstagramEmbedPage && !triedInstagramCanonicalFallback) {
                    switchInstagramToCanonical()
                }
            }
        }

        @JavascriptInterface
        fun onHardServerLock() {
            runOnUiThread {
                if (!isNativePlaying && !isVideoRevealed) {
                    showError(
                        "18+ Account-Locked Video",
                        "This creator strictly restricted this video on the server to logged-in 18+ accounts only, so it cannot be streamed without an account."
                    )
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebViewIfNeeded() {
        if (webInitialized) return

        webView.setBackgroundColor(Color.BLACK)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            loadsImagesAutomatically = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = if (currentPlatform == UrlCleaner.Platform.INSTAGRAM) {
                StreamExtractor.DESKTOP_UA
            } else {
                StreamExtractor.MOBILE_CHROME_UA
            }
            setSupportMultipleWindows(false)
        }

        webView.addJavascriptInterface(WebVideoBridge(), "LinkPlayBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val reqUrl = request?.url?.toString() ?: return null
                if (!isNativePlaying && sniffedStreamUrl == null &&
                    reqUrl !in failedNativeUrls && isDirectVideoUrl(reqUrl)
                ) {
                    sniffedStreamUrl = reqUrl
                    val pageRef = currentUrl
                    runOnUiThread {
                        playDirectVideoUrl(reqUrl, pageRef)
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: ""
                if (scheme != "http" && scheme != "https") {
                    return true
                }
                val host = uri.host?.lowercase() ?: ""
                if (host.contains("play.google.com") || host.contains("apps.apple.com")) {
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)

                if (currentPlatform == UrlCleaner.Platform.INSTAGRAM && !triedInstagramEmbed && url != null) {
                    val embed = extractInstagramEmbedUrl(url)
                    if (embed != null) {
                        triedInstagramEmbed = true
                        isInstagramEmbedPage = true
                        currentUrl = cleanInstagramCanonicalUrl(url)
                        view?.loadUrl(embed)
                        return
                    }
                }

                if (!isNativePlaying) {
                    tvVideoTitle.text = sanitizeTitle(view?.title)
                }

                injectPureVideoMode(view, forceIsolate = false)
                activityScope.launch {
                    for (attempt in 1..14) {
                        delay(260)
                        if (isWebMode && !isNativePlaying) {
                            injectPureVideoMode(webView, forceIsolate = (attempt >= 8))
                        } else {
                            break
                        }
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val code = error?.errorCode ?: return
                    if (code == ERROR_HOST_LOOKUP || code == ERROR_CONNECT || code == ERROR_TIMEOUT) {
                        if (!isNativePlaying) {
                            showError(
                                "Connection Error",
                                "Couldn't load the video. Check your internet connection and retry."
                            )
                        }
                    }
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (!isVideoRevealed && newProgress > 0) {
                    val mapped = (20 + (newProgress * 0.7)).toInt().coerceAtMost(90)
                    updateProgressUi(mapped)
                }
                if (newProgress >= 45 && isWebMode && !isNativePlaying) {
                    injectPureVideoMode(view, forceIsolate = false)
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (webFullscreenView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                webFullscreenView = view
                customViewCallback = callback
                webFullscreenContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                webFullscreenContainer.visibility = View.VISIBLE
                topOverlay.visibility = View.GONE
            }

            override fun onHideCustomView() {
                exitWebFullscreen()
            }
        }

        webInitialized = true
    }

    private fun loadWebViewSilently(url: String) {
        initWebViewIfNeeded()

        webView.settings.userAgentString = if (currentPlatform == UrlCleaner.Platform.INSTAGRAM) {
            StreamExtractor.DESKTOP_UA
        } else {
            StreamExtractor.MOBILE_CHROME_UA
        }

        isWebMode = true
        webViewContainer.visibility = View.VISIBLE
        webView.onResume()
        webView.loadUrl(url)
    }

    private fun extractInstagramEmbedUrl(url: String): String? {
        val match = Regex("""instagram\.com/(reel|reels|p|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(url) ?: return null
        val rawType = match.groupValues[1].lowercase()
        val type = if (rawType == "reels") "reel" else rawType
        val code = match.groupValues[2]
        return "https://www.instagram.com/$type/$code/embed/"
    }

    private fun cleanInstagramCanonicalUrl(url: String): String {
        val match = Regex("""instagram\.com/(reel|reels|p|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(url) ?: return url
        val rawType = match.groupValues[1].lowercase()
        val type = if (rawType == "reels") "reel" else rawType
        val code = match.groupValues[2]
        return "https://www.instagram.com/$type/$code/"
    }

    private fun isDirectVideoUrl(rawUrl: String): Boolean {
        val u = rawUrl.lowercase()
        if (u.startsWith("blob:") || u.startsWith("data:")) return false
        val isMp4 = u.contains(".mp4") && (
            u.contains("fbcdn.net") ||
                u.contains("cdninstagram.com") ||
                u.contains("scontent") ||
                u.contains("tiktokcdn.com") ||
                u.contains("byteoversea.com") ||
                u.contains("ibytedtos.com") ||
                u.contains("video")
            )
        val isMimeVideo = u.contains("mime_type=video_mp4") || u.contains("content-type=video")
        return (isMp4 || isMimeVideo) && !u.contains(".m4a") && !u.contains("bytestart=")
    }

    private fun sanitizeTitle(raw: String?): String {
        val t = raw?.trim().orEmpty()
        if (t.isBlank()) return "Now Playing"
        val cleaned = t
            .replace(Regex("""\s*[\|\-•]\s*(Instagram|TikTok|Facebook).*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(Instagram|TikTok|Facebook)\s*[\|\-•:]?\s*""", RegexOption.IGNORE_CASE), "")
            .trim()
        val lower = cleaned.lowercase()
        if (cleaned.isBlank() ||
            lower == "instagram" ||
            lower == "tiktok" ||
            lower == "facebook" ||
            lower == "watch" ||
            lower == "video" ||
            lower == "about:blank" ||
            lower.contains("log in") ||
            lower.contains("sign up")
        ) {
            return "Now Playing"
        }
        return cleaned
    }

    private fun injectPureVideoMode(view: WebView?, forceIsolate: Boolean) {
        if (view == null || !isWebMode || isNativePlaying) return
        val js = """
            (function() {
              try {
                if (!document.getElementById('lp-black-style')) {
                  var st = document.createElement('style');
                  st.id = 'lp-black-style';
                  st.textContent = 'html, body { background: #000 !important; margin: 0 !important; padding: 0 !important; overflow: hidden !important; }';
                  (document.head || document.documentElement).appendChild(st);
                }

                var isIg = location.hostname.indexOf('instagram.com') !== -1;
                var isIgEmbed = isIg && location.pathname.indexOf('/embed') !== -1;

                if (isIg && window.LinkPlayBridge) {
                  var html = document.documentElement ? document.documentElement.innerHTML : '';
                  var m = html.match(/"video_url"\s*:\s*"([^"]+)"/);
                  if (m && m[1]) {
                    try {
                      var decoded = JSON.parse('"' + m[1] + '"');
                      if (decoded && decoded.indexOf('http') === 0) {
                        window.LinkPlayBridge.onVideoUrlFound(decoded);
                        return;
                      }
                    } catch(e2) {}
                  }
                }

                // Auto-dismiss soft 18+ prompts, cookie dialogs, and app banners
                var btns = document.querySelectorAll('button, a, div[role="button"], span');
                for (var i = 0; i < btns.length; i++) {
                  var t = (btns[i].innerText || btns[i].textContent || '').trim().toLowerCase();
                  if (t === 'not now' || t === 'stay on web' || t === 'continue on web' ||
                      t === 'dismiss' || t === 'watch anyway' || t === 'see video' ||
                      t === 'see post' || t === 'i am 18 or older' || t === 'yes, continue') {
                    btns[i].click();
                  }
                }

                if (isIg) {
                  var playEls = document.querySelectorAll('.VideoSpritePlayButton, .EmbedVideo, [aria-label="Play"], [aria-label="Play video"], svg[aria-label="Play"]');
                  for (var pIdx = 0; pIdx < playEls.length; pIdx++) {
                    var target = playEls[pIdx].closest ? (playEls[pIdx].closest('button, a, div') || playEls[pIdx]) : playEls[pIdx];
                    if (target && target.click) target.click();
                  }
                }

                var videos = document.querySelectorAll('video');
                var mainVideo = null;
                for (var v = 0; v < videos.length; v++) {
                  var vSrc = videos[v].currentSrc || videos[v].src || '';
                  if (window.LinkPlayBridge && vSrc.indexOf('http') === 0 && vSrc.indexOf('blob:') !== 0 && vSrc.indexOf('.m4a') === -1) {
                    window.LinkPlayBridge.onVideoUrlFound(vSrc);
                    return;
                  }
                  if (!mainVideo || videos[v].offsetHeight > mainVideo.offsetHeight) {
                    mainVideo = videos[v];
                  }
                }

                if (!mainVideo) {
                  var bodyTxt = (document.body ? document.body.innerText : '').toLowerCase();
                  var isHardAgeWall = bodyTxt.indexOf('age-restricted content') !== -1 ||
                    bodyTxt.indexOf("people under 18 can't see") !== -1 ||
                    bodyTxt.indexOf('you must be 18') !== -1;

                  if (isHardAgeWall && !isIgEmbed && window.LinkPlayBridge) {
                    window.LinkPlayBridge.onHardServerLock();
                    return;
                  }
                  if (isIgEmbed && __FORCE_ISOLATE__ && window.LinkPlayBridge) {
                    window.LinkPlayBridge.onInstagramEmbedUnavailable();
                  }
                  return;
                }

                // Surgical DOM isolation: keep ONLY <video>, hide ALL platform chrome
                var keep = new Set();
                var anc = mainVideo;
                while (anc) {
                  keep.add(anc);
                  if (anc !== mainVideo && anc.style) {
                    anc.style.setProperty('transform', 'none', 'important');
                    anc.style.setProperty('filter', 'none', 'important');
                    anc.style.setProperty('perspective', 'none', 'important');
                    anc.style.setProperty('overflow', 'visible', 'important');
                    anc.style.setProperty('background', '#000', 'important');
                    anc.style.setProperty('visibility', 'visible', 'important');
                    anc.style.setProperty('opacity', '1', 'important');
                  }
                  anc = anc.parentElement;
                }
                anc = mainVideo;
                while (anc && anc.parentElement) {
                  var sibs = anc.parentElement.children;
                  for (var s = 0; s < sibs.length; s++) {
                    if (!keep.has(sibs[s])) {
                      sibs[s].style.setProperty('display', 'none', 'important');
                    }
                  }
                  anc = anc.parentElement;
                }

                mainVideo.setAttribute('playsinline', 'true');
                mainVideo.setAttribute('webkit-playsinline', 'true');
                mainVideo.controls = true;
                mainVideo.muted = false;
                mainVideo.style.cssText = 'position:fixed !important;inset:0 !important;top:0 !important;left:0 !important;width:100vw !important;height:100vh !important;max-width:100vw !important;max-height:100vh !important;object-fit:contain !important;background:#000 !important;z-index:2147483647 !important;display:block !important;visibility:visible !important;opacity:1 !important;';

                if (mainVideo.paused) {
                  var p = mainVideo.play();
                  if (p && p.catch) p.catch(function() {
                    mainVideo.muted = true;
                    var p2 = mainVideo.play();
                    if (p2 && p2.catch) p2.catch(function(){});
                  });
                }

                var ready = mainVideo.readyState >= 2 || mainVideo.videoWidth > 0 || !mainVideo.paused || __FORCE_ISOLATE__;
                if (ready && window.LinkPlayBridge) {
                  window.LinkPlayBridge.onWebVideoReady();
                }
              } catch(e) {}
            })();
        """.trimIndent().replace("__FORCE_ISOLATE__", forceIsolate.toString())
        view.evaluateJavascript(js, null)
    }

    private fun exitWebFullscreen() {
        val fsView = webFullscreenView ?: return
        webFullscreenContainer.removeView(fsView)
        webFullscreenContainer.visibility = View.GONE
        webFullscreenView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        topOverlay.visibility = View.VISIBLE
    }

    private fun stopWebView() {
        if (!webInitialized) return
        exitWebFullscreen()
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.onPause()
    }

    private fun showError(title: String, message: String) {
        cancelAllJobs()
        releasePlayer()
        stopWebView()
        loadingOverlay.visibility = View.GONE
        webViewContainer.visibility = View.GONE
        playerView.visibility = View.GONE
        errorContainer.visibility = View.VISIBLE
        topOverlay.visibility = View.VISIBLE
        tvErrorTitle.text = title
        tvErrorMessage.text = message
    }

    private fun openInExternalBrowser(url: String) {
        val uri = Uri.parse(url)
        try {
            val chromeIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.android.chrome")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(chromeIntent)
        } catch (_: ActivityNotFoundException) {
            try {
                val browserIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val chooser = Intent.createChooser(browserIntent, "Open in Browser")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    chooser.putExtra(
                        Intent.EXTRA_EXCLUDE_COMPONENTS,
                        arrayOf(
                            ComponentName(this, PlayerActivity::class.java),
                            ComponentName(this, MainActivity::class.java)
                        )
                    )
                }
                startActivity(chooser)
            } catch (_: Exception) {
                Toast.makeText(this, "No external browser found.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun enterPipIfSupported() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(9, 16))
                    .build()
                enterPictureInPictureMode(params)
            } catch (_: Exception) {
                Toast.makeText(this, "Picture-in-Picture unavailable.", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "PiP not supported on this device.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        topOverlay.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
    }

    private fun extractFirstUrl(text: String): String? {
        val regex = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        return regex.find(text)?.value?.trimEnd('.', ',', ')', ']', '"', '\'')
    }

    private fun releasePlayer() {
        exoPlayer?.release()
        exoPlayer = null
        playerView.player = null
    }

    override fun onPause() {
        super.onPause()
        if (webInitialized) {
            CookieManager.getInstance().flush()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isInPictureInPictureMode) {
                webView.onPause()
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isInPictureInPictureMode) {
            exoPlayer?.pause()
        }
    }

    override fun onResume() {
        super.onResume()
        if (webInitialized && isWebMode) {
            webView.onResume()
        }
    }

    override fun onDestroy() {
        cancelAllJobs()
        activityScope.cancel()
        releasePlayer()
        if (webInitialized) {
            exitWebFullscreen()
            webView.removeJavascriptInterface("LinkPlayBridge")
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.removeAllViews()
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_VIDEO_URL = "extra_video_url"
    }
}