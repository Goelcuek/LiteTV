package dev.litetv

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import dev.litetv.data.Backup
import dev.litetv.data.Importer
import dev.litetv.net.PhoneServer
import dev.litetv.player.PlayerActivity
import dev.litetv.ui.MainActivity
import dev.litetv.ui.PlaylistActivity
import java.lang.ref.WeakReference
import android.graphics.Bitmap
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import dev.litetv.net.Http
import dev.litetv.net.HttpDownloader
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import java.util.Locale

class App : Application(), ImageLoaderFactory {

    private val main = Handler(Looper.getMainLooper())
    private var started = 0
    /** How often the user has left LiteTV; Home refreshes when this changed. */
    var timesLeft = 0
        private set
    /** Is any LiteTV screen showing? */
    val inFront get() = started > 0
    private var resumed: WeakReference<Activity>? = null
    private val stopServer = Runnable { PhoneServer.stop() }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Keep the details of a crash so the next launch can show them (and they can be shared).
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val v = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
                filesDir.resolve(CRASH_FILE).writeText(
                    "LiteTV $v · Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) · ${android.os.Build.MODEL}\n\n" +
                        android.util.Log.getStackTraceString(e)
                )
            }
            previous?.uncaughtException(t, e)
        }
        val locale = Locale.getDefault()
        val country = locale.country.ifEmpty { "US" }
        dev.litetv.player.MiniHost.init(this)
        NewPipe.init(
            HttpDownloader(Http.client),
            Localization.fromLocale(locale),
            ContentCountry(country)
        )
        // Answers YouTube's "confirm you're not a bot" check (BotGuard in a hidden WebView).
        dev.litetv.net.PoTokens.install(this)
        setUpPhoneServer()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) {
                started++
                main.removeCallbacks(stopServer)
                Thread { PhoneServer.start() }.start()
            }
            override fun onActivityStopped(a: Activity) {
                // The phone page only works while LiteTV is on screen.
                if (--started <= 0) {
                    started = 0
                    if (!a.isChangingConfigurations) timesLeft++
                    main.postDelayed(stopServer, 5000)
                }
            }
            override fun onActivityResumed(a: Activity) { resumed = WeakReference(a); dev.litetv.ui.FrameMeter.update(a) }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }

    private fun setUpPhoneServer() {
        PhoneServer.onPlay = { text ->
            val id = Regex("(?:[?&]v=|youtu\\.be/|/shorts/|/live/|/embed/)([\\w-]{11})").find(text)?.groupValues?.get(1)
                ?: text.trim().takeIf { Regex("[\\w-]{11}").matches(it) }
            val list = Regex("[?&]list=([\\w-]+)").find(text)?.groupValues?.get(1)
            when {
                id != null -> {
                    val url = "https://www.youtube.com/watch?v=$id"
                    main.post { startActivity(PlayerActivity.intent(this, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    "Playing on the TV ✓"
                }
                list != null -> {
                    val url = "https://www.youtube.com/playlist?list=$list"
                    main.post { startActivity(PlaylistActivity.intent(this, url, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    "Opened the playlist on the TV ✓"
                }
                else -> "That doesn't look like a YouTube link"
            }
        }
        PhoneServer.onImport = { bytes ->
            if (Backup.isBackup(bytes)) PhoneServer.onRestore(bytes)
            else {
                val msg = "Imported ${Importer.import(bytes)} new channels ✓"
                main.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                msg
            }
        }
        PhoneServer.onRestore = { bytes ->
            require(Backup.isBackup(bytes)) { "That isn't a LiteTV backup file" }
            main.post {
                val a = resumed?.get()
                if (a == null || a.isFinishing) {
                    Toast.makeText(this, "Open LiteTV to restore the backup", Toast.LENGTH_LONG).show()
                    return@post
                }
                dev.litetv.ui.GlassAlert.Builder(a)
                    .setTitle("Restore backup?")
                    .setMessage("A backup was sent from your phone. Restoring replaces all history, subscriptions, playlists, profiles and settings on this TV.")
                    .setPositiveButton("Restore") { _, _ ->
                        runCatching { Backup.restore(bytes) }
                            .onSuccess {
                                Toast.makeText(this, "Backup restored", Toast.LENGTH_LONG).show()
                                startActivity(Intent(this, MainActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                            }
                            .onFailure { Toast.makeText(this, "Restore failed: ${it.message}", Toast.LENGTH_LONG).show() }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            "Check the TV and confirm the restore."
        }
        PhoneServer.backup = { Backup.export() }
        PhoneServer.code = { dev.litetv.data.Profiles.phoneCode }
    }

    /**
     * Thumbnail loader tuned for low-RAM TV boxes:
     *  - RGB_565 halves bitmap memory (thumbnails have no alpha),
     *  - small memory cache, bitmaps are decoded at view size only,
     *  - shares the app's OkHttp connection pool.
     */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(Http.client)
        .bitmapConfig(Bitmap.Config.RGB_565)
        .allowHardware(true)
        .crossfade(false)
        .memoryCache {
            MemoryCache.Builder(this).maxSizePercent(
                // Phones have the memory to keep more thumbnails decoded: scrolling back needs no re-decode.
                if (resources.configuration.smallestScreenWidthDp < 600 && !isTvDevice()) 0.2 else 0.12
            ).build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("thumbs"))
                .maxSizeBytes(48L * 1024 * 1024)
                .build()
        }
        .respectCacheHeaders(false)
        .build()

    private fun isTvDevice() =
        (getSystemService(UI_MODE_SERVICE) as android.app.UiModeManager).currentModeType ==
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            coil.Coil.imageLoader(this).memoryCache?.clear()
        }
    }

    companion object {
        lateinit var instance: App
            private set
        const val CRASH_FILE = "last_crash.txt"
    }
}
