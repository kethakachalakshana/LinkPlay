package com.kethaka.linkplay

import android.app.Application
import android.content.Context
import com.kethaka.linkplay.engine.VideoQuality
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class LinkPlayApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            ensureEngineReady(this@LinkPlayApp)
        }
    }

    companion object {
        private const val PREFS_NAME = "linkplay_prefs"
        private const val KEY_QUALITY = "video_quality"

        private val initMutex = Mutex()
        @Volatile
        private var engineInitialized = false

        suspend fun ensureEngineReady(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
            if (engineInitialized) return@withContext Result.success(Unit)
            initMutex.withLock {
                if (engineInitialized) return@withContext Result.success(Unit)
                runCatching {
                    YoutubeDL.getInstance().init(context.applicationContext)
                    engineInitialized = true
                }
            }
        }

        fun getSavedQuality(context: Context): VideoQuality {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedId = prefs.getString(KEY_QUALITY, VideoQuality.AUTO.id)
            return VideoQuality.fromId(savedId)
        }

        fun saveQuality(context: Context, quality: VideoQuality) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_QUALITY, quality.id)
                .apply()
        }
    }
}