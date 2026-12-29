package com.kethaka.linkplay

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.ui.PlayerView
import com.google.android.material.button.MaterialButton
import com.kethaka.linkplay.engine.ExtractedStream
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

    private lateinit var webViewContainer: LinearLayout
    private lateinit var webViewProgress: ProgressBar
    private lateinit var webView: WebView
    private lateinit var webActionBar: LinearLayout
    private lateinit var tvWebHint: TextView
    private lateinit var btnWebRetryNative: MaterialButton
    private lateinit var btnWebReload: MaterialButton
    private lateinit var btnWebExternal: MaterialButton
    private lateinit var webFullscreenContainer: FrameLayout

    private lateinit var loadingOverlay: LinearLayout
    private lateinit var tvLoadingStatus: TextView
    private lateinit var tvLoadingUrl: TextView

    private lateinit var errorContainer: FrameLayout
    private lateinit var tvErrorTitle: TextView
    private lateinit var tvErrorMessage: TextView
    private lateinit var btnRetry: MaterialButton
    private lateinit var btnUpdateEngineError: MaterialButton
    private lateinit var btnOpenBrowserError: MaterialButton

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var extractJob: Job? = null
    private var exoPlayer: ExoPlayer? = null
    private var webInitialized = false
    private var isWebMode = false
    private var isNativePlaying = false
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

        currentUrl = UrlCleaner.cleanUrl(incoming)
        currentPlatform = UrlCleaner.detectPlatform(currentUrl)
        tvPlatformBadge.text = currentPlatform.displayName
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
        webViewProgress = findViewById(R.id.webViewProgress)
        webView = findViewById(R.id.webView)
        webActionBar = findViewById(R.id.webActionBar)
        tvWebHint = findViewById(R.id.tvWebHint)
        btnWebRetryNative = findViewById(R.id.btnWebRetryNative)
        btnWebReload = findViewById(R.id.btnWebReload)
        btnWebExternal = findViewById(R.id.btnWebExternal)
        webFullscreenContainer = findViewById(R.id.webFullscreenContainer)

        loadingOverlay = findViewById(R.id.loadingOverlay)
        tvLoadingStatus = findViewById(R.id.tvLoadingStatus)
        tvLoadingUrl = findViewById(R.id.tvLoadingUrl)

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
        btnOpenBrowserTop.setOnClickListener {
            val activeUrl = if (isWebMode) webView.url ?: currentUrl else currentUrl
            openInExternalBrowser(activeUrl)
        }

        btnWebRetryNative.setOnClickListener { startNativeExtractionOnly(currentUrl) }
        btnWebReload.setOnClickListener {
            if (webInitialized) {
                webView.reload()
            } else {
                showWebPlayer(currentUrl)
            }
        }
        btnWebExternal.setOnClickListener {
            openInExternalBrowser(webView.url ?: currentUrl)
        }

        btnRetry.setOnClickListener { startFastPlayback(currentUrl) }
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
        if (isWebMode && webInitialized && webView.canGoBack()) {
            webView.goBack()
            return
        }
        finish()
    }

    /**
     * FAST RACE MODE:
     * Immediately starts loading the WebView in the foreground so users see the video
     * in ~2-3 seconds instead of waiting 30 seconds for yt-dlp.
     * In parallel, tries yt-dlp for native ad-free ExoPlayer; if it succeeds quickly,
     * smoothly switches to Native HD playback.
     */
    private fun startFastPlayback(url: String) {
        extractJob?.cancel()
        releasePlayer()
        isNativePlaying = false
        showWebPlayer(url, "Loading fast...")

        val prefs = getSharedPreferences("linkplay_prefs", Context.MODE_PRIVATE)
        val quality = VideoQuality.fromId(prefs.getString("video_quality", VideoQuality.AUTO.id))

        extractJob = activityScope.launch {
            val result = StreamExtractor.extract(this@PlayerActivity, url, quality)
            result.onSuccess { stream ->
                if (!isFinishing && !isDestroyed) {
                    playStream(stream)
                }
            }.onFailure {
                // Keep WebView playing cleanly without interrupting the user
                if (isWebMode) {
                    tvWebHint.text = "Web Player Mode"
                }
            }
        }
    }

    private fun startNativeExtractionOnly(url: String) {
        extractJob?.cancel()
        stopWebView()
        isWebMode = false
        isNativePlaying = false

        errorContainer.visibility = View.GONE
        webViewContainer.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        loadingOverlay.visibility = View.VISIBLE
        tvLoadingStatus.text = "Extracting ${currentPlatform.displayName} stream..."
        tvLoadingUrl.text = url
        tvPlatformBadge.text = currentPlatform.displayName
        tvVideoTitle.text = "Loading..."

        val prefs = getSharedPreferences("linkplay_prefs", Context.MODE_PRIVATE)
        val quality = VideoQuality.fromId(prefs.getString("video_quality", VideoQuality.AUTO.id))

        extractJob = activityScope.launch {
            val result = StreamExtractor.extract(this@PlayerActivity, url, quality)
            result.onSuccess { stream ->
                playStream(stream)
            }.onFailure { err ->
                Toast.makeText(
                    this@PlayerActivity,
                    "Using Web Player (${err.message})",
                    Toast.LENGTH_SHORT
                ).show()
                showWebPlayer(url)
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun playStream(stream: ExtractedStream) {
        releasePlayer()
        stopWebView()
        isWebMode = false
        isNativePlaying = true
        currentPlatform = stream.platform

        loadingOverlay.visibility = View.GONE
        errorContainer.visibility = View.GONE
        webViewContainer.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        tvPlatformBadge.text = "${stream.platform.displayName} • Native"
        tvVideoTitle.text = stream.title

        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12000)
            .setReadTimeoutMs(15000)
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

        exoPlayer = ExoPlayer.Builder(this).build().also { player ->
            playerView.player = player
            player.setMediaSource(finalSource)
            player.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    isNativePlaying = false
                    showWebPlayer(stream.originalUrl, "Web Player Mode")
                }
            })
            player.prepare()
            player.playWhenReady = true
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebViewIfNeeded() {
        if (webInitialized) return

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
            userAgentString = StreamExtractor.MOBILE_CHROME_UA
            setSupportMultipleWindows(false)
        }

        webView.webViewClient = object : WebViewClient() {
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
                webViewProgress.visibility = View.GONE
                val title = view?.title?.trim()
                if (!isNativePlaying) {
                    tvVideoTitle.text = if (!title.isNullOrBlank()) title else "${currentPlatform.displayName} Web Player"
                }
                injectPopupDismissAndAutoPlay(view)
                activityScope.launch {
                    delay(1200)
                    if (isWebMode) injectPopupDismissAndAutoPlay(webView)
                    delay(2000)
                    if (isWebMode) injectPopupDismissAndAutoPlay(webView)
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
                                "Couldn't load the web page. Check your internet connection and retry."
                            )
                        }
                    }
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    webViewProgress.visibility = View.VISIBLE
                    webViewProgress.progress = newProgress
                } else {
                    webViewProgress.visibility = View.GONE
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
                webActionBar.visibility = View.GONE
            }

            override fun onHideCustomView() {
                exitWebFullscreen()
            }
        }

        webInitialized = true
    }

    /**
     * Dismisses TikTok "Watch this video on TikTok / Not now" modals,
     * hides app-install banners, and triggers inline video playback.
     */
    private fun injectPopupDismissAndAutoPlay(view: WebView?) {
        if (view == null || !isWebMode) return
        val js = """
            (function() {
              try {
                // 1. Click "Not now" / "Continue on web" / dismiss buttons
                var btns = document.querySelectorAll('button, a, div[role="button"]');
                for (var i = 0; i < btns.length; i++) {
                  var t = (btns[i].innerText || btns[i].textContent || '').trim().toLowerCase();
                  if (t === 'not now' || t === 'stay on web' || t === 'continue on web' || t === 'dismiss') {
                    btns[i].click();
                  }
                }

                // 2. Ensure inline video elements can play automatically
                var videos = document.querySelectorAll('video');
                for (var v = 0; v < videos.length; v++) {
                  videos[v].setAttribute('playsinline', 'true');
                  videos[v].setAttribute('webkit-playsinline', 'true');
                  videos[v].controls = true;
                  if (videos[v].paused) {
                    var p = videos[v].play();
                    if (p && p.catch) p.catch(function(){});
                  }
                }

                // 3. Hide sticky bottom "Open App" banners (Instagram / TikTok)
                var links = document.querySelectorAll('a, button');
                for (var j = 0; j < links.length; j++) {
                  var txt = (links[j].innerText || '').trim().toLowerCase();
                  if (txt === 'open instagram' || txt === 'open app' || txt === 'get the full experience') {
                    links[j].style.display = 'none';
                  }
                }
              } catch(e) {}
            })();
        """.trimIndent()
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
        if (isWebMode) {
            webActionBar.visibility = View.VISIBLE
        }
    }

    private fun showWebPlayer(url: String, hint: String = "Web Player Mode") {
        initWebViewIfNeeded()

        isWebMode = true
        loadingOverlay.visibility = View.GONE
        errorContainer.visibility = View.GONE
        playerView.visibility = View.GONE
        webViewContainer.visibility = View.VISIBLE
        webActionBar.visibility = View.VISIBLE
        tvPlatformBadge.text = "${currentPlatform.displayName} • Web Player"
        tvVideoTitle.text = "Loading..."
        tvWebHint.text = hint

        webView.onResume()
        webView.loadUrl(url)
    }

    private fun stopWebView() {
        if (!webInitialized) return
        exitWebFullscreen()
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.onPause()
    }

    private fun showError(title: String, message: String) {
        releasePlayer()
        stopWebView()
        loadingOverlay.visibility = View.GONE
        webViewContainer.visibility = View.GONE
        playerView.visibility = View.GONE
        errorContainer.visibility = View.VISIBLE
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
        if (isInPictureInPictureMode) {
            topOverlay.visibility = View.GONE
            webActionBar.visibility = View.GONE
        } else {
            if (webFullscreenView == null) {
                topOverlay.visibility = View.VISIBLE
                if (isWebMode) {
                    webActionBar.visibility = View.VISIBLE
                }
            }
        }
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
        extractJob?.cancel()
        activityScope.cancel()
        releasePlayer()
        if (webInitialized) {
            exitWebFullscreen()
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