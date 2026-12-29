package dev.litetv

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.request.SuccessResult
import dev.litetv.data.Card
import dev.litetv.data.Store
import dev.litetv.data.Video
import dev.litetv.player.PlayerActivity
import dev.litetv.player.PhonePlayerUi
import dev.litetv.ui.CardAdapter
import dev.litetv.ui.ChannelActivity
import dev.litetv.ui.DetailsActivity
import dev.litetv.ui.MainActivity
import dev.litetv.ui.PlaylistActivity
import dev.litetv.ui.SearchActivity
import dev.litetv.ui.SettingsActivity
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Draws the main screens with made-up videos so the design can be looked at (SHOTS=1, test branches only). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class ShotsBase(private val device: String) {

    private val titles = listOf(
        "How the Alps were made, in ten minutes", "Making fresh pasta by hand", "Night train across Norway (4K)",
        "Building a tiny synth from scratch", "The quiet genius of old maps", "Street food tour: Istanbul at midnight",
        "Why bridges sing in the wind", "Restoring a 1960s radio", "Ocean sounds for deep sleep", "Learn chess openings fast",
    )
    private val cards = titles.mapIndexed { i, t ->
        Card(type = Card.VIDEO, url = "https://www.youtube.com/watch?v=%011d".format(i + 1), title = t,
            subtitle = "Channel ${'A' + i} • ${i + 2}.3M views • ${i + 1} days ago", thumb = "https://x/$i.jpg", duration = 312L + i * 77,
            channelName = "Channel ${'A' + i}")
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(700, TimeUnit.MILLISECONDS)

    @Before fun setUp() {
        assumeTrue(System.getenv("SHOTS") == "1")
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        if (device == "tv") shadowOf(ctx.packageManager).setSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK, true)
        Coil.setImageLoader(ImageLoader.Builder(ctx).components {
            add(coil.intercept.Interceptor { chain ->
                val h = Math.abs(chain.request.data.toString().hashCode())
                val b = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
                val c = Canvas(b)
                val a = Color.HSVToColor(floatArrayOf((h % 360).toFloat(), 0.75f, 0.9f))
                val z = Color.HSVToColor(floatArrayOf(((h / 7) % 360).toFloat(), 0.6f, 0.35f))
                c.drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 640f, 360f, a, z, Shader.TileMode.CLAMP) })
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF }
                for (k in 0..4) c.drawCircle(80f + k * 130, 90f + (h shr k) % 200, 24f + (h shr (k + 3)) % 60, p)
                SuccessResult(android.graphics.drawable.BitmapDrawable(ctx.resources, b), chain.request, DataSource.MEMORY)
            })
        }.build())
    }

    private fun log(s: String) = java.io.File("build/shots").run { mkdirs(); java.io.File(this, "log.txt").appendText(s + "\n") }

    private fun shot(a: Activity, name: String) {
        idle()
        val v = a.window.decorView
        val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        val t = HandlerThread("copy").apply { start() }
        val done = CountDownLatch(1)
        var how = "window"
        val ok = runCatching {
            PixelCopy.request(a.window, bmp, { done.countDown() }, Handler(t.looper))
            shadowOf(t.looper).idle(); done.await(10, TimeUnit.SECONDS)
        }.onFailure { log("$name: " + it.stackTraceToString().take(900)) }.getOrDefault(false)
        if (!ok) { how = "software"; v.draw(Canvas(bmp)) }
        val w = if (device == "phone") 480 else 960
        val out = Bitmap.createScaledBitmap(bmp, w, bmp.height * w / bmp.width, true)
        val dir = java.io.File("build/shots").apply { mkdirs() }
        java.io.File(dir, "$device-$name.jpg").outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 78, it) }
        log("$device-$name ${v.width}x${v.height} $how")
    }

    private fun fill(a: Activity) {
        val f = a.javaClass.getDeclaredField("adapter").apply { isAccessible = true }
        (f.get(a) as CardAdapter).submit(cards)
        a.findViewById<View?>(R.id.ambient)?.let { (it as dev.litetv.ui.AmbientView).show(cards[0].thumb) }
        a.findViewById<View?>(R.id.loading)?.visibility = View.GONE
    }

    private fun video() = Video(
        url = cards[2].url, id = "00000000003", title = cards[2].title, uploader = "Channel C", uploaderUrl = "https://www.youtube.com/@c",
        uploaderAvatar = "https://x/av.jpg", uploaderSubs = 1_240_000, thumb = cards[2].thumb, bigThumb = null, duration = 900,
        views = 4_300_000, likes = 98_000, date = "2 days ago",
        description = "Eight hours through the mountains, from Oslo to Bergen.\nFilmed from the driver's cab in one take.\nChapters below.",
        live = false, related = cards, subtitles = emptyList(), audioChoices = emptyList(), info = null, fallback = null,
    )

    @Test fun shots() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        for (theme in listOf(1, 0)) {
            Store.theme = theme
            Store.clearHistory()
            val n = if (theme == 1) "glass" else "classic"
            Store.addRelated("Seed", cards)
            ActivityScenario.launch(MainActivity::class.java).use { s -> s.onActivity { a ->
                idle()
                val l = a.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list)
                if (device == "phone") l.scrollBy(0, 500)
                else { l.findViewById<View?>(R.id.thumb)?.let { t -> generateSequence(t) { it.parent as? View }.firstOrNull { it.isFocusable }?.let { it.isFocusableInTouchMode = true; it.requestFocus() } }; idle(); idle() }
                shot(a, "$n-home")
                a.findViewById<dev.litetv.ui.GlassFrameLayout?>(R.id.nav_glass)?.tabLens?.let { lens ->
                    // The lens held halfway between two tabs.
                    val bar = a.findViewById<View>(R.id.nav_glass)
                    lens.withoutShader = true
                    val step = bar.width / 5f
                    for ((act, x) in listOf(0 to step / 2, 2 to step / 2 + 40, 2 to step / 2 + 40 + step * 1.5f))
                        android.view.MotionEvent.obtain(0, 0, act, x, bar.height / 2f, 0).let { bar.dispatchTouchEvent(it); it.recycle() }
                    shot(a, "$n-lens")
                    log("lens at ${lens.motion.position} lift ${lens.motion.liftX} glass ${lens.motion.glassPresence}")
                }
            } }
            val shorts = titles.mapIndexed { i, t -> Card(type = Card.VIDEO, url = "https://www.youtube.com/watch?v=%011d".format(i + 50),
                title = t, channelName = "Channel ${'A' + i}", views = 1_200_000L * (i + 1), short = true, thumb = "https://x/s$i.jpg") }
            if (device == "phone") {
                ActivityScenario.launch(MainActivity::class.java).use { s -> s.onActivity { a ->
                    idle()
                    MainActivity::class.java.getDeclaredMethod("addRow", dev.litetv.ui.Row::class.java).apply { isAccessible = true }
                        .invoke(a, dev.litetv.ui.Row("Shorts", shorts, shorts = true))
                    idle()
                    val l = a.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list)
                    for (k in 0..3) { l.scrollBy(0, 480); idle() }
                    shot(a, "$n-shelf")
                    dev.litetv.player.ShortsActivity.open(a, shorts, 0)
                } }
                ActivityScenario.launch<dev.litetv.player.ShortsActivity>(android.content.Intent(ctx, dev.litetv.player.ShortsActivity::class.java)).use { s ->
                    s.onActivity { a -> shot(a, "$n-shorts") }
                }
            }
            dev.litetv.data.WatchClock.clear()
            listOf(5400, 1500, 0, 8100, 2700, 6300, 3900, 4000, 3000).forEachIndexed { d, sec ->
                val day = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, -d) }.time
                dev.litetv.data.WatchClock.add(day, "Channel ${'A' + d % 5}", sec)
            }
            ActivityScenario.launch(dev.litetv.ui.StatsActivity::class.java).use { s -> s.onActivity { a -> idle(); shot(a, "$n-stats") } }
            ActivityScenario.launch(SearchActivity::class.java).use { s -> s.onActivity { a ->
                idle(); fill(a); idle()
                a.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list).scrollBy(0, 260)
                shot(a, "$n-search")
            } }
            ActivityScenario.launch<ChannelActivity>(ChannelActivity.intent(ctx, "https://www.youtube.com/@c", "Channel C")).use { s ->
                s.onActivity { a -> idle(); fill(a); shot(a, "$n-channel") }
            }
            ActivityScenario.launch<PlaylistActivity>(PlaylistActivity.intent(ctx, "https://www.youtube.com/playlist?list=PL1", "Evening watch")).use { s ->
                s.onActivity { a -> idle(); fill(a); shot(a, "$n-playlist") }
            }
            ActivityScenario.launch(SettingsActivity::class.java).use { s -> s.onActivity { a -> shot(a, "$n-settings") } }
            ActivityScenario.launch<DetailsActivity>(DetailsActivity.intent(ctx, cards[2].url, cards[2].title)).use { s ->
                s.onActivity { a ->
                    a.findViewById<dev.litetv.ui.AmbientView>(R.id.ambient).show(cards[2].thumb)
                    shot(a, "$n-details")
                }
            }
            ActivityScenario.launch<PlayerActivity>(PlayerActivity.intent(ctx, cards[2].url, cards[2].title)).use { s ->
                s.onActivity { a ->
                    idle()
                    val f = PlayerActivity::class.java.getDeclaredField("phoneUi").apply { isAccessible = true }
                    (f.get(a) as? PhonePlayerUi)?.let { it.showVideo(video()); it.setRelated(cards) }
                    if (f.get(a) == null) {
                        // The controls, as after pressing Up.
                        a.findViewById<android.widget.TextView>(R.id.title).text = video().title + ": eight hours through the mountains, filmed from the driver's cab"
                        PlayerActivity::class.java.getDeclaredMethod("showByline", Video::class.java).apply { isAccessible = true }.invoke(a, video())
                        a.findViewById<View>(R.id.error_box)?.visibility = View.GONE
                        a.findViewById<View>(R.id.loading).visibility = View.GONE
                        a.findViewById<View>(R.id.btn_chapters).visibility = View.VISIBLE
                        a.findViewById<View>(R.id.btn_captions).visibility = View.VISIBLE
                        a.findViewById<androidx.media3.ui.PlayerView>(R.id.player).showController()
                        a.findViewById<View>(R.id.btn_channel).apply { isFocusableInTouchMode = true; requestFocus() }
                        shot(a, "$n-controls")
                    }
                    if (f.get(a) == null) PlayerActivity::class.java.getDeclaredMethod("showRecs").apply { isAccessible = true }.invoke(a)
                    shot(a, "$n-player")
                }
            }
        }
        Store.theme = 0
        Store.clearHistory()
    }
}

// Android 12: real blur, without the Android 13 lens shader, which the desktop renderer can't compile.
@Config(sdk = [32], application = App::class, qualifiers = "w411dp-h891dp-port-xhdpi")
class PhoneShotsTest : ShotsBase("phone")

// The user's kind of TV: Android 11, no live blur.
@Config(sdk = [30], application = App::class, qualifiers = "w960dp-h540dp-land-television-xhdpi")
class TvShotsTest : ShotsBase("tv")
