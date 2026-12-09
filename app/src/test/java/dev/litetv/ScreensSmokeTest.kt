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
        val play = PlayerActivity.intent(ApplicationProvider.getApplicationContext(), "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "Test")
        ActivityScenario.launch<PlayerActivity>(play).use { idle() }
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

    private fun unused(i: Intent) = i
}

@Config(qualifiers = "w411dp-h891dp-port-xxhdpi")
class PhoneScreensTest : ScreensSmokeBase()

@Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
class TvScreensTest : ScreensSmokeBase()
