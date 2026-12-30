package com.kethaka.linkplay

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.kethaka.linkplay.engine.StreamExtractor
import com.kethaka.linkplay.engine.VideoQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var tvWhatsappLinkStatus: TextView
    private lateinit var btnWhatsappSetup: MaterialButton
    private lateinit var etVideoUrl: EditText
    private lateinit var btnPasteLink: MaterialButton
    private lateinit var btnPlayLink: MaterialButton
    private lateinit var btnQualitySaver: MaterialButton
    private lateinit var btnQualityAuto: MaterialButton
    private lateinit var btnQualityHd: MaterialButton
    private lateinit var tvEngineVersion: TextView
    private lateinit var btnUpdateEngine: MaterialButton

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvWhatsappLinkStatus = findViewById(R.id.tvWhatsappLinkStatus)
        btnWhatsappSetup = findViewById(R.id.btnWhatsappSetup)
        etVideoUrl = findViewById(R.id.etVideoUrl)
        btnPasteLink = findViewById(R.id.btnPasteLink)
        btnPlayLink = findViewById(R.id.btnPlayLink)
        btnQualitySaver = findViewById(R.id.btnQualitySaver)
        btnQualityAuto = findViewById(R.id.btnQualityAuto)
        btnQualityHd = findViewById(R.id.btnQualityHd)
        tvEngineVersion = findViewById(R.id.tvEngineVersion)
        btnUpdateEngine = findViewById(R.id.btnUpdateEngine)

        setupListeners()
        refreshQualityUi()
        refreshEngineVersion()
        refreshWhatsappLinkStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshWhatsappLinkStatus()
    }

    private fun setupListeners() {
        btnWhatsappSetup.setOnClickListener { openDefaultLinksSettings() }

        btnPasteLink.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            if (!clipText.isNullOrBlank()) {
                val url = extractFirstUrl(clipText) ?: clipText
                etVideoUrl.setText(url)
                etVideoUrl.setSelection(url.length)
            } else {
                Toast.makeText(this, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
            }
        }

        btnPlayLink.setOnClickListener {
            val raw = etVideoUrl.text?.toString()?.trim().orEmpty()
            val url = extractFirstUrl(raw)
            if (url.isNullOrBlank()) {
                Toast.makeText(this, "Paste a valid video link first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val intent = Intent(this, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_VIDEO_URL, url)
            }
            startActivity(intent)
        }

        btnQualitySaver.setOnClickListener { saveQuality(VideoQuality.DATA_SAVER) }
        btnQualityAuto.setOnClickListener { saveQuality(VideoQuality.AUTO) }
        btnQualityHd.setOnClickListener { saveQuality(VideoQuality.BEST_HD) }

        btnUpdateEngine.setOnClickListener {
            btnUpdateEngine.isEnabled = false
            btnUpdateEngine.text = "Updating..."
            activityScope.launch {
                val res = StreamExtractor.updateEngine(this@MainActivity)
                btnUpdateEngine.isEnabled = true
                btnUpdateEngine.text = "Update"
                val msg = res.getOrElse { "Update failed: ${it.message}" }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                refreshEngineVersion()
            }
        }
    }

    private fun openDefaultLinksSettings() {
        val pkgUri = Uri.parse("package:$packageName")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                startActivity(Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, pkgUri))
                return
            } catch (_: Exception) {
                // Fallback to App Details below
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
        } catch (_: Exception) {
            Toast.makeText(this, "Open Android Settings > Apps > LinkPlay > Open by default", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshWhatsappLinkStatus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val manager = getSystemService(DomainVerificationManager::class.java)
                val userState = manager?.getDomainVerificationUserState(packageName)
                if (userState != null) {
                    val enabledCount = if (userState.isLinkHandlingAllowed) {
                        userState.hostToStateMap.values.count {
                            it == DomainVerificationUserState.DOMAIN_STATE_SELECTED ||
                                it == DomainVerificationUserState.DOMAIN_STATE_VERIFIED
                        }
                    } else {
                        0
                    }
                    val total = userState.hostToStateMap.size
                    if (enabledCount > 0) {
                        tvWhatsappLinkStatus.text = "Active ($enabledCount/$total links enabled) • Ready for WhatsApp"
                        btnWhatsappSetup.text = "Manage WhatsApp Link Settings"
                        return
                    } else {
                        tvWhatsappLinkStatus.text = "Not enabled yet • Tap below to open WhatsApp links here"
                        btnWhatsappSetup.text = "Enable WhatsApp Link Opening"
                        return
                    }
                }
            } catch (_: Exception) {
                // Fall through to generic hint
            }
        }
        tvWhatsappLinkStatus.text = "Tap below to set LinkPlay as default for WhatsApp links"
        btnWhatsappSetup.text = "Enable WhatsApp Link Opening"
    }

    private fun saveQuality(quality: VideoQuality) {
        getSharedPreferences("linkplay_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("video_quality", quality.id)
            .apply()
        refreshQualityUi()
    }

    private fun refreshQualityUi() {
        val prefs = getSharedPreferences("linkplay_prefs", Context.MODE_PRIVATE)
        val current = VideoQuality.fromId(prefs.getString("video_quality", VideoQuality.AUTO.id))
        val activeColor = ContextCompat.getColor(this, R.color.accent_cyan)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)

        listOf(
            btnQualitySaver to VideoQuality.DATA_SAVER,
            btnQualityAuto to VideoQuality.AUTO,
            btnQualityHd to VideoQuality.BEST_HD
        ).forEach { (btn, q) ->
            val selected = (q == current)
            btn.setTextColor(if (selected) activeColor else inactiveColor)
            btn.strokeWidth = if (selected) 3 else 1
        }
    }

    private fun refreshEngineVersion() {
        activityScope.launch {
            val ver = StreamExtractor.getEngineVersion(this@MainActivity)
            tvEngineVersion.text = "Engine: $ver"
        }
    }

    private fun extractFirstUrl(text: String): String? {
        val regex = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        return regex.find(text)?.value?.trimEnd('.', ',', ')', ']', '"', '\'')
    }

    override fun onDestroy() {
        activityScope.cancel()
        super.onDestroy()
    }
}