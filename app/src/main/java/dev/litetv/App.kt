package dev.litetv

import android.app.Application
import android.content.ComponentCallbacks2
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

    override fun onCreate() {
        super.onCreate()
        instance = this
        val locale = Locale.getDefault()
        val country = locale.country.ifEmpty { "US" }
        NewPipe.init(
            HttpDownloader(Http.client),
            Localization.fromLocale(locale),
            ContentCountry(country)
        )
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
            MemoryCache.Builder(this).maxSizePercent(0.12).build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("thumbs"))
                .maxSizeBytes(48L * 1024 * 1024)
                .build()
        }
        .respectCacheHeaders(false)
        .build()

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            coil.Coil.imageLoader(this).memoryCache?.clear()
        }
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
