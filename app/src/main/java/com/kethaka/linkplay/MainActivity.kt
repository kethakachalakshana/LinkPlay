package com.kethaka.linkplay

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.kethaka.linkplay.databinding.ActivityMainBinding
import com.kethaka.linkplay.engine.StreamExtractor
import com.kethaka.linkplay.engine.UrlCleaner
import com.kethaka.linkplay.engine.VideoQuality
import com.kethaka.linkplay.updater.AppUpdateInfo
import com.kethaka.linkplay.updater.GitHubUpdater
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var latestUpdate: AppUpdateInfo? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvVersion.text = "v${BuildConfig.VERSION_NAME}"

        setupQualityChips()
        setupClickListeners()
        refreshEngineVersion()
        checkGitHubAppUpdate()
    }

    override fun onResume() {
        super.onResume()
        refreshAutoOpenStatus()
    }

    private fun setupQualityChips() {
        val current = LinkPlayApp.getSavedQuality(this)
        when (current) {
            VideoQuality.DATA_SAVER -> binding.chipDataSaver.isChecked = true
            VideoQuality.AUTO -> binding.chipAuto.isChecked = true
            VideoQuality.BEST_HD -> binding.chipBestHd.isChecked = true
        }

        binding.chipGroupQuality.setOnCheckedStateChangeListener { _, checkedIds ->
            val selected = when (checkedIds.firstOrNull()) {
                R.id.chipDataSaver -> VideoQuality.DATA_SAVER
                R.id.chipBestHd -> VideoQuality.BEST_HD
                else -> VideoQuality.AUTO
            }
            LinkPlayApp.saveQuality(this, selected)
        }
    }

    private fun setupClickListeners() {
        binding.btnEnableAutoOpen.setOnClickListener {
            openDefaultLinksSettings()
        }

        binding.btnPastePlay.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            val url = UrlCleaner.extractFirstUrl(clipText)
            if (url != null) {
                binding.etUrlInput.setText(url)
                launchPlayer(url)
            } else {
                Toast.makeText(this, "No valid video link found in clipboard", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnPlayUrl.setOnClickListener {
            val raw = binding.etUrlInput.text?.toString()
            val url = UrlCleaner.extractFirstUrl(raw)
            if (url != null) {
                launchPlayer(url)
            } else {
                binding.etUrlInput.error = "Paste a valid Facebook, Instagram, or TikTok link"
            }
        }

        binding.btnUpdateEngine.setOnClickListener {
            runEngineUpdate()
        }

        binding.btnDownloadUpdate.setOnClickListener {
            val url = latestUpdate?.downloadUrl ?: return@setOnClickListener
            openExternalUrl(url)
        }
    }

    private fun launchPlayer(url: String) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_VIDEO_URL, url)
        }
        startActivity(intent)
    }

    private fun refreshAutoOpenStatus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val manager = getSystemService(DomainVerificationManager::class.java)
                val userState = manager.getDomainVerificationUserState(packageName)
                val hostMap = userState?.hostToStateMap ?: emptyMap()
                val enabledCount = hostMap.values.count {
                    it == DomainVerificationUserState.DOMAIN_STATE_SELECTED ||
                        it == DomainVerificationUserState.DOMAIN_STATE_VERIFIED
                }
                val totalCount = hostMap.size

                if (enabledCount > 0) {
                    setStatusBadge("ACTIVE ($enabledCount/$totalCount)", "#16A34A", "#1A22C55E")
                    binding.tvSetupDesc.text =
                        "WhatsApp links for enabled platforms open directly in LinkPlay."
                    binding.btnEnableAutoOpen.text = "Manage Enabled Links"
                } else {
                    setStatusBadge("SETUP NEEDED", "#F59E0B", "#26F59E0B")
                    binding.tvSetupDesc.text =
                        "One-time setup: Tap below -> Open by default -> Add link -> select Facebook, Instagram & TikTok."
                    binding.btnEnableAutoOpen.text = "Enable Auto-Open Links"
                }
            } catch (_: Exception) {
                setStatusBadge("CHECK SETTINGS", "#38BDF8", "#2638BDF8")
            }
        } else {
            setStatusBadge("READY", "#16A34A", "#1A22C55E")
            binding.tvSetupDesc.text =
                "Tap any Facebook, Instagram, or TikTok link in WhatsApp and choose LinkPlay -> Always."
            binding.btnEnableAutoOpen.text = "Open App Settings"
        }
    }

    private fun setStatusBadge(label: String, textColorHex: String, bgColorHex: String) {
        binding.badgeSetupStatus.text = label
        binding.badgeSetupStatus.setTextColor(Color.parseColor(textColorHex))
        val bg = GradientDrawable().apply {
            cornerRadius = 50f
            setColor(Color.parseColor(bgColorHex))
        }
        binding.badgeSetupStatus.background = bg
    }

    private fun openDefaultLinksSettings() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            }
            startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(fallback)
        }
    }

    private fun refreshEngineVersion() {
        lifecycleScope.launch {
            LinkPlayApp.ensureEngineReady(this@MainActivity)
            val version = StreamExtractor.getEngineVersion(this@MainActivity)
            binding.tvEngineVersion.text = "yt-dlp Engine: $version"
        }
    }

    private fun runEngineUpdate() {
        binding.btnUpdateEngine.isEnabled = false
        binding.progressEngineUpdate.visibility = View.VISIBLE
        binding.tvEngineVersion.text = "Checking for yt-dlp engine updates..."

        lifecycleScope.launch {
            val result = StreamExtractor.updateEngine(this@MainActivity)
            binding.btnUpdateEngine.isEnabled = true
            binding.progressEngineUpdate.visibility = View.GONE

            result.onSuccess { message ->
                val version = StreamExtractor.getEngineVersion(this@MainActivity)
                binding.tvEngineVersion.text = "yt-dlp Engine: $version"
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                refreshEngineVersion()
                Toast.makeText(
                    this@MainActivity,
                    "Update failed: ${err.message ?: "Check internet"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun checkGitHubAppUpdate() {
        lifecycleScope.launch {
            val update = GitHubUpdater.checkForUpdate() ?: return@launch
            latestUpdate = update
            binding.tvUpdateTitle.text = "LinkPlay v${update.latestVersion} Available"
            binding.tvUpdateNotes.text = update.releaseNotes.take(140)
            binding.cardUpdateBanner.visibility = View.VISIBLE
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, "No browser found to open link", Toast.LENGTH_SHORT).show()
        }
    }
}