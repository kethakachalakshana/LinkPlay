package com.kethaka.linkplay

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import com.kethaka.linkplay.databinding.ActivityPlayerBinding
import com.kethaka.linkplay.engine.ExtractedStream
import com.kethaka.linkplay.engine.StreamExtractor
import com.kethaka.linkplay.engine.UrlCleaner
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private var exoPlayer: ExoPlayer? = null
    private var extractJob: Job? = null
    private var currentUrl: String? = null

    private val streamHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()
        setupButtons()

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun setupButtons() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnPip.setOnClickListener { enterPipModeIfSupported() }

        binding.btnOpenBrowserTop.setOnClickListener {
            currentUrl?.let { openInSystemBrowser(it) }
        }

        binding.btnRetry.setOnClickListener {
            currentUrl?.let { startExtraction(it) }
        }

        binding.btnOpenBrowserError.setOnClickListener {
            currentUrl?.let { openInSystemBrowser(it) }
        }

        binding.btnUpdateEngineError.setOnClickListener {
            updateEngineAndRetry()
        }

        binding.playerView.setControllerVisibilityListener(
            androidx.media3.ui.PlayerView.ControllerVisibilityListener { visibility ->
                if (!isInPipMode()) {
                    binding.topOverlay.visibility = visibility
                }
            }
        )
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) {
            finish()
            return
        }

        val rawCandidate = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> intent.getStringExtra(EXTRA_VIDEO_URL)
        }

        val url = UrlCleaner.extractFirstUrl(rawCandidate)
        if (url.isNullOrBlank()) {
            Toast.makeText(this, "No playable link found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        currentUrl = url
        startExtraction(url)
    }

    private fun startExtraction(url: String) {
        extractJob?.cancel()
        releasePlayer()

        val cleaned = UrlCleaner.cleanUrl(url)
        val platform = UrlCleaner.detectPlatform(cleaned)
        val quality = LinkPlayApp.getSavedQuality(this)

        binding.errorContainer.visibility = View.GONE
        binding.loadingOverlay.visibility = View.VISIBLE
        binding.topOverlay.visibility = View.VISIBLE
        binding.tvPlatformBadge.text = platform.displayName
        binding.tvVideoTitle.text = "Loading..."
        binding.tvLoadingStatus.text = "Extracting ${platform.displayName} stream (${quality.label})..."
        binding.tvLoadingUrl.text = cleaned

        extractJob = lifecycleScope.launch {
            val result = StreamExtractor.extract(this@PlayerActivity, cleaned, quality)
            result.onSuccess { stream ->
                playStream(stream)
            }.onFailure { err ->
                showError(
                    title = "Couldn't Play ${platform.displayName} Video",
                    message = err.message ?: "Unable to extract stream for this link."
                )
            }
        }
    }

    private fun playStream(stream: ExtractedStream) {
        binding.loadingOverlay.visibility = View.GONE
        binding.errorContainer.visibility = View.GONE
        binding.tvPlatformBadge.text = stream.platform.displayName
        binding.tvVideoTitle.text = stream.title

        val dataSourceFactory = OkHttpDataSource.Factory(streamHttpClient).apply {
            if (stream.headers.isNotEmpty()) {
                setDefaultRequestProperties(stream.headers)
            }
            stream.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                ?.value
                ?.let { setUserAgent(it) }
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        val videoSource = mediaSourceFactory.createMediaSource(MediaItem.fromUri(stream.videoUrl))

        val finalMediaSource = if (!stream.audioUrl.isNullOrBlank()) {
            val audioSource = mediaSourceFactory.createMediaSource(MediaItem.fromUri(stream.audioUrl))
            MergingMediaSource(videoSource, audioSource)
        } else {
            videoSource
        }

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                showError(
                    title = "Playback Interrupted",
                    message = "The video stream expired or was blocked (${error.errorCodeName}). Tap Retry or open in browser."
                )
            }
        })

        exoPlayer = player
        binding.playerView.player = player
        player.setMediaSource(finalMediaSource)
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.playWhenReady = true
        player.prepare()
    }

    private fun showError(title: String, message: String) {
        binding.loadingOverlay.visibility = View.GONE
        binding.topOverlay.visibility = View.VISIBLE
        binding.tvErrorTitle.text = title
        binding.tvErrorMessage.text = message
        binding.errorContainer.visibility = View.VISIBLE
    }

    private fun updateEngineAndRetry() {
        binding.btnUpdateEngineError.isEnabled = false
        binding.btnUpdateEngineError.text = "Updating..."
        lifecycleScope.launch {
            val res = StreamExtractor.updateEngine(this@PlayerActivity)
            binding.btnUpdateEngineError.isEnabled = true
            binding.btnUpdateEngineError.text = "Update Engine"
            res.onSuccess { msg ->
                Toast.makeText(this@PlayerActivity, msg, Toast.LENGTH_SHORT).show()
                currentUrl?.let { startExtraction(it) }
            }.onFailure { err ->
                Toast.makeText(
                    this@PlayerActivity,
                    "Engine update failed: ${err.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openInSystemBrowser(url: String) {
        try {
            val browserIntent = Intent.makeMainSelectorActivity(
                Intent.ACTION_MAIN,
                Intent.CATEGORY_APP_BROWSER
            ).apply {
                data = Uri.parse(url)
            }
            startActivity(browserIntent)
        } catch (_: Exception) {
            try {
                val chooser = Intent.createChooser(Intent(Intent.ACTION_VIEW, Uri.parse(url)), "Open in Browser")
                startActivity(chooser)
            } catch (_: Exception) {
                Toast.makeText(this, "No browser app found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun enterPipModeIfSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Toast.makeText(this, "Picture-in-Picture requires Android 8+", Toast.LENGTH_SHORT).show()
            return
        }
        val videoSize = exoPlayer?.videoSize
        val aspectRatio = if (videoSize != null && videoSize.width > 0 && videoSize.height > 0) {
            val ratio = videoSize.width.toFloat() / videoSize.height.toFloat()
            when {
                ratio < 0.5f -> Rational(1, 2)
                ratio > 2.2f -> Rational(22, 10)
                else -> Rational(videoSize.width, videoSize.height)
            }
        } else {
            Rational(9, 16)
        }

        val params = PictureInPictureParams.Builder()
            .setAspectRatio(aspectRatio)
            .build()

        try {
            enterPictureInPictureMode(params)
        } catch (_: Exception) {
            // Ignore if device restricts PiP
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (exoPlayer?.isPlaying == true) {
            enterPipModeIfSupported()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            binding.topOverlay.visibility = View.GONE
            binding.playerView.useController = false
        } else {
            binding.playerView.useController = true
            binding.topOverlay.visibility = View.VISIBLE
        }
    }

    private fun isInPipMode(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun releasePlayer() {
        binding.playerView.player = null
        exoPlayer?.release()
        exoPlayer = null
    }

    override fun onPause() {
        super.onPause()
        if (!isInPipMode()) {
            exoPlayer?.pause()
        }
    }

    override fun onStop() {
        super.onStop()
        if (isInPipMode()) {
            releasePlayer()
            finish()
        }
    }

    override fun onDestroy() {
        extractJob?.cancel()
        releasePlayer()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_VIDEO_URL = "extra_video_url"
    }
}