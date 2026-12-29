package dev.litetv

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.litetv.data.Store
import dev.litetv.player.PlayerActivity
import dev.litetv.ui.MainActivity
import dev.litetv.ui.SearchActivity
import dev.litetv.ui.SettingsActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper

/**
 * Opens every main screen in both themes, on a phone and on a TV, and switches theme while
 * Settings is open (what a user does). Any crash fails the build with its full stack trace.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
abstract class ScreensSmokeBase {

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun open(theme: Int) {
        Store.theme = theme
        ActivityScenario.launch(MainActivity::class.java).use { idle(); it.recreate(); idle() }
        ActivityScenario.launch(SearchActivity::class.java).use { idle() }
        ActivityScenario.launch(SettingsActivity::class.java).use { idle() }
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        ActivityScenario.launch<dev.litetv.ui.ChannelActivity>(dev.litetv.ui.ChannelActivity.intent(ctx, "https://www.youtube.com/@test", "Test")).use { idle() }
        ActivityScenario.launch<dev.litetv.ui.PlaylistActivity>(dev.litetv.ui.PlaylistActivity.intent(ctx, "https://www.youtube.com/playlist?list=PL1", "Test")).use { idle() }
        ActivityScenario.launch<dev.litetv.ui.DetailsActivity>(dev.litetv.ui.DetailsActivity.intent(ctx, "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "Test")).use { idle() }
        val play = PlayerActivity.intent(ApplicationProvider.getApplicationContext(), "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "Test")
        ActivityScenario.launch<PlayerActivity>(play).use { idle() }
    }

    @Test fun shortsAndStats() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        fun short(i: Int) = dev.litetv.data.Card(type = dev.litetv.data.Card.VIDEO, url = "https://www.youtube.com/watch?v=%011d".format(i),
            title = "Short $i", channelName = "Channel $i", short = true)
        for (theme in listOf(0, 1)) {
            Store.theme = theme
            dev.litetv.data.WatchClock.clear()
            ActivityScenario.launch(dev.litetv.ui.StatsActivity::class.java).use { idle() }
            dev.litetv.data.WatchClock.add(java.util.Date(), "Channel A", 900)
            ActivityScenario.launch(dev.litetv.ui.StatsActivity::class.java).use { idle(); it.recreate(); idle() }
            dev.litetv.player.ShortsActivity::class.java // the feed, and leaving and returning to it
            ActivityScenario.launch(MainActivity::class.java).use { m ->
                m.onActivity { dev.litetv.player.ShortsActivity.open(it, (1..6).map(::short), 1) }
            }
            ActivityScenario.launch<dev.litetv.player.ShortsActivity>(Intent(ctx, dev.litetv.player.ShortsActivity::class.java)).use { sc ->
                idle()
                sc.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED); idle()
                sc.onActivity { a ->
                    dev.litetv.player.ShortsActivity::class.java.getDeclaredMethod("showComments", String::class.java)
                        .apply { isAccessible = true }.invoke(a, short(1).url)
                    idle()
                    @Suppress("DEPRECATION") a.onBackPressed()
                    org.junit.Assert.assertFalse("Back should only close the comments", a.isFinishing)
                    idle()
                }
            }
        }
        dev.litetv.data.WatchClock.clear()
        Store.theme = 0
    }

    @Test fun classicScreens() = open(0)

    @Test fun glassScreens() = open(1)

    @Test fun switchThemeInSettings() {
        Store.theme = 0
        ActivityScenario.launch(SettingsActivity::class.java).use { s ->
            idle()
            Store.theme = 1
            s.recreate(); idle()
            Store.theme = 0
            s.recreate(); idle()
        }
        Store.theme = 1
        ActivityScenario.launch(MainActivity::class.java).use { idle() }
        Store.theme = 0
    }

    /** The whole sign-in, with a pretend YouTube: code shown, a hiccup, approved on the phone, signed in. */
    @Test fun signInFinishes() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        ctx.getSharedPreferences("account", 0).edit().clear()
            .putString("client_id", "id").putString("client_secret", "secret").commit()
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val real = dev.litetv.net.TvAuth.send
        dev.litetv.net.TvAuth.send = { url, _, _ ->
            when {
                url.endsWith("/device/code") -> 200 to org.json.JSONObject(
                    """{"device_code":"d","user_code":"ABC-DEF","verification_url":"https://www.google.com/device","interval":5,"expires_in":1800}""")
                url.endsWith("/token") -> when (asked.incrementAndGet()) {
                    1 -> 428 to org.json.JSONObject("""{"error":"authorization_pending"}""")
                    2 -> throw java.io.IOException("Wi-Fi hiccup")
                    else -> 200 to org.json.JSONObject("""{"access_token":"a","refresh_token":"r","expires_in":3600}""")
                }
                else -> 200 to org.json.JSONObject()
            }
        }
        try {
            for (theme in listOf(0, 1)) {
                Store.theme = theme
                asked.set(0)
                dev.litetv.net.TvAuth.signOut()
                ActivityScenario.launch(SettingsActivity::class.java).use { sc ->
                    idle()
                    sc.onActivity { a ->
                        SettingsActivity::class.java.getDeclaredMethod("signIn").apply { isAccessible = true }.invoke(a)
                    }
                    var tries = 0
                    while (!dev.litetv.net.TvAuth.signedIn && tries++ < 150) {
                        Thread.sleep(20)
                        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
                    }
                    org.junit.Assert.assertTrue("theme $theme: asked ${asked.get()} times, never signed in", dev.litetv.net.TvAuth.signedIn)
                }
            }
        } finally {
            dev.litetv.net.TvAuth.send = real
            dev.litetv.net.TvAuth.signOut()
            Store.theme = 0
        }
    }

    @Suppress("unused")
    /** Opens and closes menus (list, single choice, buttons, custom view) in both themes. */
    @Test fun menus() {
        for (theme in listOf(0, 1)) {
            Store.theme = theme
            ActivityScenario.launch(MainActivity::class.java).use { sc ->
                idle()
                sc.onActivity { a ->
                    val d1 = dev.litetv.ui.GlassAlert.Builder(a).setTitle("Options").setMessage("Pick one")
                        .setItems(arrayOf("Quality", "Speed")) { _, _ -> }
                        .setPositiveButton("OK", null).setNegativeButton("Cancel", null).setNeutralButton("More", null)
                        .show()
                    idle()
                    org.junit.Assert.assertTrue(d1.isShowing)
                    d1.dismiss(); idle()
                    org.junit.Assert.assertFalse(d1.isShowing)
                    val d2 = dev.litetv.ui.GlassAlert.Builder(a).setTitle("Speed")
                        .setSingleChoiceItems(arrayOf("1x", "2x"), 1) { d, _ -> d.dismiss() }
                        .setView(android.widget.EditText(a))
                        .show()
                    idle(); d2.cancel(); idle()
                }
            }
        }
        Store.theme = 0
    }

    private fun firstTitles(a: MainActivity): List<String> {
        val rv = a.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list)
        rv.measure(android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(2000, android.view.View.MeasureSpec.EXACTLY))
        rv.layout(0, 0, 1080, 2000)
        val out = ArrayList<String>()
        fun walk(v: android.view.View) {
            if (v.id == R.id.title && v is android.widget.TextView) out += v.text.toString()
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(rv)
        return out
    }

    /** Opening Home again shows other recommendations; coming back from a video keeps them. */
    @Test fun homeRefreshes() {
        for (theme in listOf(0, 1)) {
            Store.theme = theme
            Store.clearHistory()
            for (s in 1..4) Store.addRelated("Seed $s", (1..15).map {
                dev.litetv.data.Card(type = dev.litetv.data.Card.VIDEO,
                    url = "https://www.youtube.com/watch?v=%011d".format(s * 100 + it), title = "Rec $s-$it")
            })
            ActivityScenario.launch(MainActivity::class.java).use { sc ->
                idle()
                sc.onActivity { a ->
                    val first = firstTitles(a)
                    org.junit.Assert.assertTrue("no recommendations shown", first.any { it.startsWith("Rec ") })
                    a.findViewById<android.view.View>(R.id.nav_home).performClick(); idle()
                    val second = firstTitles(a)
                    org.junit.Assert.assertNotEquals("Home did not refresh", first, second)
                    a.findViewById<android.view.View>(R.id.nav_music).performClick(); idle()
                    a.findViewById<android.view.View>(R.id.nav_home).performClick(); idle()
                    org.junit.Assert.assertNotEquals("Home did not refresh after a tab switch", second, firstTitles(a))
                }
                var before = emptyList<String>()
                sc.onActivity { before = firstTitles(it) }
                sc.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
                sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED); idle()
                sc.onActivity { org.junit.Assert.assertEquals("lost its place", before, firstTitles(it).take(before.size)) /* rows may still load below */ }
                sc.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED); idle()
                sc.onActivity { org.junit.Assert.assertNotEquals("Home did not refresh on reopen", before, firstTitles(it)) }
            }
        }
        Store.theme = 0
        Store.clearHistory()
    }

    /** Clicking a comment opens its replies, clicking again closes them, without loading twice. */
    @Test fun commentReplies() {
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            idle()
            sc.onActivity { a ->
                fun comment(t: String, page: org.schabi.newpipe.extractor.Page? = null) =
                    dev.litetv.data.Repo.Comment("@a", t, 3, "1 day ago", false, false, if (page != null) 3 else 0, page)
                val p1 = org.schabi.newpipe.extractor.Page("https://x/1")
                val p2 = org.schabi.newpipe.extractor.Page("https://x/2")
                var loads = 0
                val v = dev.litetv.ui.CommentsDialog.thread(a, comment("top", p1), 16f) { p ->
                    loads++
                    if (p === p1) listOf(comment("r1"), comment("r2")) to p2 else listOf(comment("r3")) to null
                } as android.view.ViewGroup
                val top = v.getChildAt(0)
                val replies = v.getChildAt(2) as android.view.ViewGroup
                org.junit.Assert.assertEquals(android.view.View.GONE, replies.visibility)
                top.performClick(); idle()
                org.junit.Assert.assertEquals(android.view.View.VISIBLE, replies.visibility)
                org.junit.Assert.assertEquals(3, replies.childCount) // 2 replies + "Show more"
                replies.getChildAt(2).performClick(); idle()
                org.junit.Assert.assertEquals(3, replies.childCount) // 3 replies, nothing more
                top.performClick()
                org.junit.Assert.assertEquals(android.view.View.GONE, replies.visibility)
                top.performClick(); idle()
                org.junit.Assert.assertEquals(2, loads)
            }
        }
    }

    private fun unused(i: Intent) = i
}

@Config(qualifiers = "w411dp-h891dp-port-xxhdpi")
class PhoneScreensTest : ScreensSmokeBase() {
    /** Upright, the phone's own buttons stay visible and nothing important sits under them. */
    @Test fun playerKeepsSystemButtons() {
        val play = PlayerActivity.intent(ApplicationProvider.getApplicationContext(), "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "Test")
        ActivityScenario.launch<PlayerActivity>(play).use { sc ->
            sc.onActivity { a ->
                a.onWindowFocusChanged(true)
                shadowOf(Looper.getMainLooper()).idle()
                @Suppress("DEPRECATION")
                org.junit.Assert.assertEquals(0, a.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
                val root = a.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
                val bars = androidx.core.view.WindowInsetsCompat.Builder()
                    .setInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars(), androidx.core.graphics.Insets.of(0, 90, 0, 0))
                    .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, 144)).build()
                androidx.core.view.ViewCompat.dispatchApplyWindowInsets(root, bars)
                val ui = PlayerActivity::class.java.getDeclaredField("phoneUi").apply { isAccessible = true }.get(a) as dev.litetv.player.PhonePlayerUi
                org.junit.Assert.assertEquals(90, (ui.videoRow.layoutParams as android.view.ViewGroup.MarginLayoutParams).topMargin)
                val list = dev.litetv.player.PhonePlayerUi::class.java.getDeclaredField("list").apply { isAccessible = true }.get(ui) as android.view.View
                org.junit.Assert.assertEquals(144 + 72, list.paddingBottom)
            }
        }
    }
}

@Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
class TvScreensTest : ScreensSmokeBase() {
    /** The "television" qualifier alone doesn't make LiteTV see a TV. */
    @org.junit.Before fun beTv() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        shadowOf(ctx.packageManager).setSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK, true)
        org.junit.Assert.assertTrue(dev.litetv.ui.Device.isTv(ctx))
    }

    /** Paused: the first Back only puts the controls away, the second leaves the video. */
    @Test fun backHidesControlsWhilePaused() {
        val play = PlayerActivity.intent(ApplicationProvider.getApplicationContext(), "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "Test")
        ActivityScenario.launch<PlayerActivity>(play).use { sc ->
            sc.onActivity { a ->
                fun wait() = shadowOf(Looper.getMainLooper()).idleFor(1, java.util.concurrent.TimeUnit.SECONDS)
                fun back() { for (k in 0..1) a.dispatchKeyEvent(android.view.KeyEvent(k, android.view.KeyEvent.KEYCODE_BACK)); wait() }
                a.findViewById<android.view.View>(R.id.error_box).visibility = android.view.View.GONE
                val pv = a.findViewById<androidx.media3.ui.PlayerView>(R.id.player)
                org.junit.Assert.assertEquals(android.view.View.GONE, pv.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_settings).visibility)
                pv.player!!.pause()
                pv.showController(); wait()
                org.junit.Assert.assertTrue(pv.isControllerFullyVisible)
                back()
                org.junit.Assert.assertFalse(a.isFinishing)
                org.junit.Assert.assertFalse(pv.isControllerFullyVisible)
                back()
                org.junit.Assert.assertTrue(a.isFinishing)
            }
        }
    }
}
