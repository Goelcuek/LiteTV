package dev.litetv

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import dev.litetv.data.Card
import dev.litetv.data.Recommender
import dev.litetv.data.Store
import dev.litetv.data.WatchClock
import dev.litetv.net.AccountFeed
import dev.litetv.player.PlayerGestures
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.Calendar
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
class BigFeaturesTest {

    private fun tile(id: String, title: String, time: String, style: String = "DEFAULT", type: String = "TILE_CONTENT_TYPE_VIDEO") = """
        {"tileRenderer":{"contentId":"$id","contentType":"$type",
          "header":{"tileHeaderRenderer":{"thumbnailOverlays":[{"thumbnailOverlayTimeStatusRenderer":{"text":{"simpleText":"$time"},"style":"$style"}}]}},
          "metadata":{"tileMetadataRenderer":{"title":{"simpleText":"$title"},"lines":[
            {"lineRenderer":{"items":[{"lineItemRenderer":{"text":{"runs":[{"text":"Some "},{"text":"Channel"}]}}}]}},
            {"lineRenderer":{"items":[{"lineItemRenderer":{"text":{"simpleText":"1.2M views"}}},{"lineItemRenderer":{"text":{"simpleText":"•"}}},{"lineItemRenderer":{"text":{"simpleText":"2 days ago"}}}]}}]}},
          "onLongPressCommand":{"x":{"browseId":"UC1234567890123456789012"}}}}"""

    @Test fun readsTheAccountFeed() {
        val o = JSONObject("""{"contents":{"tvBrowseRenderer":{"content":{"tvSurfaceContentRenderer":{"content":{"sectionListRenderer":{
            "contents":[{"shelfRenderer":{"content":{"horizontalListRenderer":{"items":[
                ${tile("aaaaaaaaaaa", "First", "1:02:03")}, ${tile("bbbbbbbbbbb", "Second", "LIVE", "LIVE")},
                ${tile("aaaaaaaaaaa", "First", "1:02:03")}, ${tile("PLxxxxxxxxxxxxxx", "A playlist", "5 videos", type = "TILE_CONTENT_TYPE_PLAYLIST")}],
                "continuations":[{"nextContinuationData":{"continuation":"row"}}]}}}}],
            "continuations":[{"nextContinuationData":{"continuation":"page"}}]}}}}}}}""")
        val c = AccountFeed.parse(o)
        assertEquals(listOf("First", "Second"), c.map { it.title })
        assertEquals("Some Channel • 1.2M views • 2 days ago", c[0].subtitle)
        assertEquals(3723L, c[0].duration)
        assertEquals("https://www.youtube.com/channel/UC1234567890123456789012", c[0].channelUrl)
        assertTrue(c[1].live)
        assertEquals("page", AccountFeed.continuation(o))
        assertTrue(AccountFeed.parse(JSONObject("{}")).isEmpty())
        assertNull(AccountFeed.continuation(JSONObject("{}")))
    }

    @Test fun accountPicksLeadTheMix() {
        fun c(s: String) = Card(type = Card.VIDEO, url = s, title = s)
        assertEquals(listOf("a1", "a2", "b1", "a3", "b2", "b3"),
            Recommender.blend(listOf("a1", "a2", "a3").map(::c), listOf("b1", "a1", "b2", "b3").map(::c).filter { it.url != "a1" }, 90).map { it.url })
    }

    @Test fun countsWatchTime() {
        WatchClock.clear()
        val now = Calendar.getInstance().apply { set(2025, 5, 15, 12, 0) }.time
        fun ago(n: Int): Date = Calendar.getInstance().apply { time = now; add(Calendar.DAY_OF_YEAR, -n) }.time
        WatchClock.add(ago(0), "A", 600)
        WatchClock.add(ago(1), "B", 3600)
        WatchClock.add(ago(1), "A", 60)
        WatchClock.add(ago(3), "B", 60)
        WatchClock.add(ago(8), "C", 120)
        val s = WatchClock.stats(now)
        assertEquals(listOf(0, 0, 0, 60, 0, 3660, 600), s.week.map { it.second })
        assertEquals(120, s.lastWeek)
        assertEquals(2, s.streak)
        assertEquals(4440, s.total)
        assertEquals(listOf("B" to 3660, "A" to 660, "C" to 120), s.channels)
        assertEquals("1 h 12 min", WatchClock.label(4320))
        WatchClock.clear()
        assertEquals(0, WatchClock.stats(now).streak)
    }

    /** Real touches on a pretend player. */
    @Test fun gestures() {
        Store.seekStep = 10
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val area = FrameLayout(a)
        a.setContentView(area)
        area.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        area.layout(0, 0, 1000, 600)
        var pos = 100_000L
        var speed = 1f
        val p = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, m, args ->
            when (m.name) {
                "getCurrentPosition" -> pos
                "getDuration" -> 300_000L
                "isPlaying" -> true
                "getPlaybackParameters" -> PlaybackParameters(speed)
                "setPlaybackSpeed" -> { speed = args!![0] as Float; null }
                "seekTo" -> { pos = args!!.last() as Long; null }
                else -> null
            }
        } as Player
        var full = true
        var filled: Boolean? = null
        val g = PlayerGestures(a, area, object : PlayerGestures.Hooks {
            override fun player() = p
            override fun allowed() = true
            override fun live() = false
            override fun fullscreen() = full
            override fun hideControls() {}
            override fun fill(on: Boolean) { filled = on }
            override fun cancelTouch(ev: MotionEvent) {}
        })
        val off = IntArray(2).also { area.getLocationInWindow(it) }
        var t = SystemClock.uptimeMillis()
        fun ev(action: Int, x: Float, y: Float): Boolean {
            val e = MotionEvent.obtain(t, t, action, x + off[0], y + off[1], 0)
            return g.onTouch(e).also { e.recycle() }
        }
        fun tap(x: Float): Boolean {
            val used = ev(MotionEvent.ACTION_DOWN, x, 300f); t += 40
            ev(MotionEvent.ACTION_UP, x, 300f); t += 100
            return used
        }
        // One tap is left to the controls; the second and third each skip.
        assertFalse(tap(900f)); assertEquals(100_000L, pos)
        assertTrue(tap(900f)); assertEquals(110_000L, pos)
        assertTrue(tap(900f)); assertEquals(120_000L, pos)
        t += 2000
        tap(100f); tap(100f); assertEquals(110_000L, pos)
        t += 2000
        // Two taps in the middle do nothing special.
        assertFalse(tap(500f)); assertFalse(tap(500f)); assertEquals(110_000L, pos)
        t += 2000

        // Hold: double speed, back to normal on release.
        ev(MotionEvent.ACTION_DOWN, 500f, 300f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        assertEquals(2f, speed)
        t += 600
        assertTrue(ev(MotionEvent.ACTION_UP, 500f, 300f))
        assertEquals(1f, speed)
        t += 2000

        // Slide on the left: brightness, but only in fullscreen.
        a.window.attributes = a.window.attributes.apply { screenBrightness = 0.2f }
        shadowOf(Looper.getMainLooper()).idle()
        // Changing the window lays it out again: aim by its current size.
        fun at(action: Int, y: Float) = ev(action, area.width * 0.1f, area.height * y)
        full = false
        at(MotionEvent.ACTION_DOWN, 0.75f); assertFalse(at(MotionEvent.ACTION_MOVE, 0.3f)); at(MotionEvent.ACTION_UP, 0.3f)
        assertEquals(0.2f, a.window.attributes.screenBrightness)
        t += 2000; full = true
        at(MotionEvent.ACTION_DOWN, 0.75f)
        assertTrue(at(MotionEvent.ACTION_MOVE, 0.6f)); at(MotionEvent.ACTION_MOVE, 0.3f)
        assertTrue(at(MotionEvent.ACTION_UP, 0.3f))
        assertTrue("brightness ${a.window.attributes.screenBrightness}", a.window.attributes.screenBrightness > 0.4f)
        assertNull(filled)
    }

    /** Text on the glass is white: whatever the video shows, the light behind it stays dark enough. */
    @Test fun reflectionsStayReadable() {
        val white = dev.litetv.ui.Reflections.tame(0xFFFFFFFF.toInt())
        assertTrue("too bright: ${Integer.toHexString(white)}", (white and 255) < 130)
        val dark = dev.litetv.ui.Reflections.tame(0xFF141414.toInt())
        assertTrue("dark scenes should still light the glass", (dark and 255) > 0x14)
        // Drawing it, before and after there's a picture, must not fail.
        val v = dev.litetv.ui.Reflections(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        v.layout(0, 0, 400, 600)
        val c = android.graphics.Canvas(android.graphics.Bitmap.createBitmap(400, 600, android.graphics.Bitmap.Config.ARGB_8888))
        v.draw(c)
        v.show(android.graphics.Bitmap.createBitmap(32, 18, android.graphics.Bitmap.Config.ARGB_8888))
        v.draw(c)
    }

    @Test fun frameCounter() {
        fun run(hz: Int, took: Long): dev.litetv.ui.FrameMeter.Result? {
            val c = dev.litetv.ui.FrameMeter.Counter()
            var r: dev.litetv.ui.FrameMeter.Result? = null
            for (k in 1..hz) c.frame(1_000_000_000L + k * 1_000_000_000L / hz, took, 120f)?.let { r = it }
            return r
        }
        assertEquals(120, run(120, 9_000_000)!!.fps); assertEquals(0, run(120, 9_000_000)!!.late)
        assertEquals(60, run(60, 9_000_000)!!.fps)
        assertEquals(100, run(60, 30_000_000)!!.late)
        // Standing still isn't slow.
        val c = dev.litetv.ui.FrameMeter.Counter()
        assertNull(c.frame(1_000_000_000L, 1, 120f)); assertNull(c.frame(9_000_000_000L, 1, 120f))
    }

    @Test fun frameCounterComesAndGoes() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        Store.showFps = true
        dev.litetv.ui.FrameMeter.update(a); dev.litetv.ui.FrameMeter.update(a)
        assertTrue(a.window.decorView.findViewById<View?>(R.id.frame_meter) != null)
        Store.showFps = false
        dev.litetv.ui.FrameMeter.update(a)
        assertNull(a.window.decorView.findViewById<View?>(R.id.frame_meter))
    }

    /** Android 15: the lists themselves ask for the high rate, and stop asking when it's turned off. */
    @Test @Config(sdk = [35]) fun listsAskForHighRate() {
        val a = Robolectric.buildActivity(dev.litetv.ui.MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val list = a.findViewById<View>(R.id.list)
        dev.litetv.ui.Device.fastestRefresh(a)
        assertFalse(a.window.isFrameRatePowerSavingsBalanced)
        assertEquals(View.REQUESTED_FRAME_RATE_CATEGORY_HIGH, list.requestedFrameRate)
        Store.highRefresh = false
        dev.litetv.ui.Device.fastestRefresh(a)
        assertTrue(a.window.isFrameRatePowerSavingsBalanced)
        assertEquals(View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT, list.requestedFrameRate)
        Store.highRefresh = true
    }

    @Test fun tabLensLiftsTravelsAndLands() {
        val m = dev.litetv.ui.PillMotion().apply { stepDp = 76f }
        m.animateTo(3)
        var frames = 0; var lift = 0f; var far = 0f; var stretch = 0f
        while (m.tick(1 / 120.0)) {
            frames++
            lift = maxOf(lift, m.liftX); far = maxOf(far, m.position); stretch = maxOf(stretch, Math.abs(m.deviation))
            assertTrue("never settles", frames < 360)
        }
        assertTrue("lift $lift", lift in 0.9f..1.3f)
        assertTrue("overshoot $far", far < 3.2f)
        assertTrue("stretch $stretch", stretch > 0.005f && stretch <= 0.12f)
        assertTrue(m.isFlat); assertEquals(3f, m.position, 0f); assertEquals(0f, m.liftX, 0f); assertEquals(0f, m.glassPresence, 0f)
        // A drag that ends where it began comes back down too.
        m.startDrag(); m.dragTo(1.2f); frames = 0
        while (m.tick(1 / 120.0)) assertTrue("held still, yet never rests", ++frames < 600)
        assertFalse(m.isFlat); assertEquals(1f, m.glassPresence, 0f)
        assertEquals(1.2f, m.position, 0.02f)
        m.release(3); frames = 0
        while (m.tick(1 / 120.0)) assertTrue(++frames < 360)
        assertEquals(3f, m.position, 0f)
    }

    @Test @Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xhdpi") fun draggingTheBarChangesTab() {
        Store.theme = 1
        val a = Robolectric.buildActivity(dev.litetv.ui.MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val bar = a.findViewById<dev.litetv.ui.GlassFrameLayout>(R.id.nav_glass)
        assertTrue(bar.tabLens != null)
        val step = a.findViewById<View>(R.id.nav_music).left - a.findViewById<View>(R.id.nav_home).left
        fun send(action: Int, x: Float) = android.view.MotionEvent.obtain(0, 0, action, x, bar.height / 2f, 0).let { bar.dispatchTouchEvent(it); it.recycle() }
        val x = step / 2f
        send(android.view.MotionEvent.ACTION_DOWN, x)
        send(android.view.MotionEvent.ACTION_MOVE, x + 40)
        send(android.view.MotionEvent.ACTION_MOVE, x + 40 + step)
        send(android.view.MotionEvent.ACTION_UP, x + 40 + step)
        assertTrue(a.findViewById<View>(R.id.nav_music).isActivated)
        assertFalse(a.findViewById<View>(R.id.nav_home).isActivated)
        assertEquals(1, bar.tabLens!!.motion.index)
    }
}
