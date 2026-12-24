package dev.litetv.ui

import kotlin.math.roundToInt
import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import dev.litetv.BuildConfig
import dev.litetv.R
import dev.litetv.data.Backup
import dev.litetv.data.Importer
import dev.litetv.data.Profiles
import dev.litetv.data.Store
import dev.litetv.net.PhoneServer
import dev.litetv.net.TvAuth
import dev.litetv.net.Updater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen settings in the style of the TV's own settings: categories on the left,
 * the selected category's settings on the right. Switches toggle with OK; choices change
 * with OK or left/right.
 */
class SettingsActivity : ComponentActivity() {

    private sealed class Row(val title: String, val desc: String)
    private class Toggle(title: String, desc: String, val get: () -> Boolean, val set: (Boolean) -> Unit) : Row(title, desc)
    private class Choice(
        title: String, desc: String, val labels: List<String>, val index: () -> Int, val set: (Int) -> Unit,
    ) : Row(title, desc)
    private class Action(title: String, desc: String, val value: () -> String? = { null }, val run: () -> Unit) : Row(title, desc)
    private class Info(title: String, desc: String, val value: () -> String? = { null }) : Row(title, desc)

    private class Section(val title: String, val desc: String, val icon: Int, val rows: () -> List<Row>)

    private lateinit var categories: LinearLayout
    private lateinit var rowsBox: LinearLayout
    /** The row views in order (rowsBox also holds divider lines between them). */
    private val rowViews = ArrayList<View>()
    private lateinit var scroll: ScrollView
    private lateinit var sectionTitle: TextView
    private lateinit var sectionDesc: TextView
    private lateinit var profileText: TextView

    private lateinit var sections: List<Section>
    private var current = 0
    private var rows: List<Row> = emptyList()

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) importFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Device.setUpBrowse(this)
        setContentView(R.layout.activity_settings)
        categories = findViewById(R.id.categories)
        rowsBox = findViewById(R.id.rows)
        scroll = findViewById(R.id.scroll)
        sectionTitle = findViewById(R.id.section_title)
        sectionDesc = findViewById(R.id.section_desc)
        profileText = findViewById(R.id.profile)

        sections = buildSections()
        val inf = LayoutInflater.from(this)
        sections.forEachIndexed { i, s ->
            val t = inf.inflate(R.layout.item_settings_category, categories, false) as TextView
            t.text = s.title
            t.setCompoundDrawablesRelativeWithIntrinsicBounds(s.icon, 0, 0, 0)
            // Moving onto a category shows its settings straight away.
            t.setOnFocusChangeListener { _, has -> if (has && current != i) show(i) }
            t.setOnClickListener { if (narrow) openOnPhone(i) else focusFirstRow() }
            t.setOnKeyListener { _, code, e ->
                if (e.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_RIGHT) { focusFirstRow(); true } else false
            }
            categories.addView(t)
        }
        updateProfile()
        // After a theme change the screen is rebuilt: come back to the same section.
        val start = (savedInstanceState?.getInt("section") ?: 0).coerceIn(0, sections.size - 1)
        show(start)
        categories.getChildAt(start).requestFocus()
        if (grouped) {
            rowsBox.background = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.glass_group)
            rowsBox.setPadding(0, (6 * resources.displayMetrics.density).toInt(), 0, (6 * resources.displayMetrics.density).toInt())
            rowsBox.clipToOutline = true
            rowsBox.outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }
        if (narrow) {
            styleForPhone()
            // Phone held upright: the category list fills the screen; a tap opens one.
            val d = resources.displayMetrics.density
            findViewById<View>(R.id.cat_panel).layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT
            scroll.setPadding((16 * d).toInt(), (24 * d).toInt(), (16 * d).toInt(), (32 * d).toInt())
            scroll.visibility = View.GONE
            if (savedInstanceState != null) openOnPhone(start)
        }
    }

    private val narrow by lazy { Device.isNarrow(this) }

    /** Liquid glass: settings sit in rounded grouped cards, like the reference design. */
    private val grouped get() = Store.theme == 1

    private fun roundBack(onClick: () -> Unit): View {
        val d = resources.displayMetrics.density
        return android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_back)
            background = Device.themed(this@SettingsActivity, R.attr.ltRoundButton)
            val p = (12 * d).toInt()
            setPadding(p, p, p, p)
            isClickable = true
            isFocusable = true
            contentDescription = "Back"
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams((48 * d).toInt(), (48 * d).toInt()).apply {
                bottomMargin = (20 * d).toInt()
            }
        }
    }

    /** Phone look: round back buttons, big titles, grouped category card with chevrons. */
    private fun styleForPhone() {
        val d = resources.displayMetrics.density
        val panel = findViewById<LinearLayout>(R.id.cat_panel)
        panel.background = null
        panel.addView(roundBack { finish() }, 0)
        (panel.getChildAt(1) as? TextView)?.apply {
            setCompoundDrawablesRelative(null, null, null, null)
            textSize = 34f
            setPadding((8 * d).toInt(), 0, 0, 0)
        }
        profileText.setPadding((8 * d).toInt(), 0, 0, 0)
        if (grouped) {
            categories.background = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.glass_group)
            categories.setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
        }
        for (k in 0 until categories.childCount) (categories.getChildAt(k) as? TextView)?.apply {
            val icon = compoundDrawablesRelative[0]
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null,
                androidx.core.content.ContextCompat.getDrawable(this@SettingsActivity, R.drawable.ic_chevron_right), null)
            (layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = if (grouped) 0 else (6 * d).toInt()
        }
        val content = scroll.getChildAt(0) as LinearLayout
        content.addView(roundBack { @Suppress("DEPRECATION") onBackPressed() }, 0)
        sectionTitle.textSize = 34f
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("section", current)
    }

    private fun openOnPhone(i: Int) {
        show(i)
        findViewById<View>(R.id.cat_panel).visibility = View.GONE
        scroll.visibility = View.VISIBLE
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Phone: Back from a category returns to the list.
        if (narrow && scroll.visibility == View.VISIBLE) {
            scroll.visibility = View.GONE
            findViewById<View>(R.id.cat_panel).visibility = View.VISIBLE
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        if (::sections.isInitialized) { updateProfile(); refresh() }
    }

    private fun updateProfile() {
        val p = Profiles.current()
        profileText.text = "Profile: " + p.name + if (p.kids) " (kids)" else ""
    }

    // ------------------------------------------------------------------ rendering

    private fun show(i: Int) {
        current = i
        for (k in 0 until categories.childCount) categories.getChildAt(k).isActivated = k == i && !narrow
        val s = sections[i]
        sectionTitle.text = s.title
        sectionDesc.text = s.desc
        rows = s.rows()
        rowsBox.removeAllViews()
        rowViews.clear()
        val inf = LayoutInflater.from(this)
        rows.forEachIndexed { idx, r ->
            val v = inf.inflate(R.layout.item_setting, rowsBox, false)
            bind(v, r)
            v.setOnClickListener { activate(idx, +1) }
            v.setOnKeyListener { _, code, e ->
                if (e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (rows.getOrNull(idx) is Choice) activate(idx, -1)
                        else categories.getChildAt(current).requestFocus()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { if (rows.getOrNull(idx) is Choice) activate(idx, +1); true }
                    else -> false
                }
            }
            if (grouped) {
                // Grouped card: rows touch, separated by an inset hairline.
                (v.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = 0
                if (idx > 0) rowsBox.addView(View(this).apply {
                    setBackgroundColor(0xFF38383A.toInt())
                    layoutParams = LinearLayout.LayoutParams(-1, maxOf(1, (0.5f * resources.displayMetrics.density).toInt())).apply {
                        marginStart = (24 * resources.displayMetrics.density).toInt()
                    }
                })
            }
            rowsBox.addView(v)
            rowViews += v
        }
        scroll.scrollTo(0, 0)
    }

    /** Re-reads every value of the current section (after a change), keeping focus. */
    private fun refresh() {
        val focused = rowViews.indices.firstOrNull { rowViews[it].hasFocus() }
        val newRows = sections[current].rows()
        if (newRows.size != rows.size) {
            show(current)
            focused?.let { rowViews.getOrNull(it.coerceAtMost(rowViews.size - 1))?.requestFocus() }
            return
        }
        rows = newRows
        rows.forEachIndexed { i, r -> rowViews.getOrNull(i)?.let { bind(it, r) } }
    }

    private fun bind(v: View, r: Row) {
        v.findViewById<TextView>(R.id.title).text = r.title
        val desc = v.findViewById<TextView>(R.id.desc)
        desc.text = r.desc
        desc.visibility = if (r.desc.isEmpty()) View.GONE else View.VISIBLE
        val value = v.findViewById<TextView>(R.id.value)
        val track = v.findViewById<View>(R.id.switch_track)
        value.visibility = View.GONE
        track.visibility = View.GONE
        when (r) {
            is Toggle -> {
                track.visibility = View.VISIBLE
                val on = r.get()
                track.isActivated = on
                val thumb = v.findViewById<View>(R.id.switch_thumb)
                thumb.layoutParams = (thumb.layoutParams as FrameLayout.LayoutParams).apply {
                    gravity = Gravity.CENTER_VERTICAL or (if (on) Gravity.END else Gravity.START)
                }
            }
            is Choice -> {
                value.visibility = View.VISIBLE
                value.text = "‹  " + r.labels[r.index().coerceIn(0, r.labels.size - 1)] + "  ›"
            }
            is Action -> {
                val x = r.value()
                value.text = if (x != null) "$x  ›" else "›"
                value.visibility = View.VISIBLE
            }
            is Info -> {
                val x = r.value()
                if (x != null) { value.text = x; value.visibility = View.VISIBLE }
            }
        }
    }

    private fun activate(idx: Int, dir: Int) {
        when (val r = rows.getOrNull(idx) ?: return) {
            is Toggle -> { r.set(!r.get()); refresh() }
            is Choice -> {
                val n = r.labels.size
                r.set(((r.index() + dir) % n + n) % n)
                refresh()
            }
            is Action -> r.run()
            is Info -> {}
        }
    }

    private fun focusFirstRow() {
        rowViews.firstOrNull()?.requestFocus()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun onOff(b: Boolean) = if (b) "On" else "Off"

    // ------------------------------------------------------------------ content

    private fun buildSections(): List<Section> {
        val heights = listOf(480, 720, 1080, 1440, 2160)
        val heightLabels = listOf("480p", "720p", "1080p (Full HD)", "1440p", "2160p (4K)")
        val codecs = listOf("avc1", "vp9", "av01")
        val codecLabels = listOf("H.264", "VP9", "AV1")
        val steps = listOf(5, 10, 15, 20, 30, 60)

        return listOfNotNull(
            if (Store.kids) null else
            Section("Account", "Sign in with Google, like the YouTube TV app. Helps when YouTube asks to \"confirm you're not a bot\".",
                R.drawable.ic_cat_profile) {
                if (TvAuth.signedIn) listOf(
                    Info("Signed in", "Videos YouTube blocks for LiteTV are fetched with your account.", { TvAuth.accountName ?: "Google account" }),
                    Toggle("My YouTube recommendations", "Home leads with what YouTube recommends to your account.",
                        { Store.accountHome }) { Store.accountHome = it },
                    Action("Sign out", "Removes the sign-in from this device. Your profiles and history stay.") {
                        confirm("Sign out?", "You can sign in again any time.") { TvAuth.signOut(); Store.saveAccountRecs(emptyList()); toast("Signed out"); refresh() }
                    },
                ) else listOf(
                    Action("Sign in", "Shows a code to enter at youtube.com/activate on your phone or computer.") { signIn() },
                )
            },
            Section("Playback", "How videos play on this TV.", R.drawable.ic_cat_playback) {
                listOf(
                    Choice("Video quality", "Videos open at this quality (or the nearest lower one a video has). " +
                        "Auto adapts to your connection instead.",
                        listOf("Auto") + heightLabels, { (listOf(0) + heights).indexOf(Store.quality).coerceAtLeast(0) }) {
                        Store.quality = (listOf(0) + heights)[it]
                    },
                    Choice("Video format", "H.264 works on every TV. VP9 and AV1 look better if your TV can decode them.",
                        codecLabels, { codecs.indexOf(Store.codec).coerceAtLeast(0) }) { Store.codec = codecs[it] },
                    Choice("Left / right skips", "How far the remote's left and right buttons jump.",
                        steps.map { "$it seconds" }, { steps.indexOf(Store.seekStep).coerceAtLeast(0) }) { Store.seekStep = steps[it] },
                    Toggle("Autoplay next video", "Plays a similar video when one ends.", { Store.autoplay }) { Store.autoplay = it },
                    Toggle("Skip sponsors and intros", "SponsorBlock: skips sponsor segments, intros and reminders.",
                        { Store.sponsorBlock }) { Store.sponsorBlock = it },
                    Toggle("Audio only", "Plays just the sound. Uses much less data; good for music and podcasts.",
                        { Store.audioOnly }) { Store.audioOnly = it },
                ) + if (Device.isTv(this)) emptyList() else listOfNotNull(
                    Toggle("Floating window", "Leaving LiteTV while a video plays keeps it on screen in a small window.",
                        { Store.pip }) { Store.pip = it }.takeIf { android.os.Build.VERSION.SDK_INT >= 30 && Device.isPhone(this) },
                    Toggle("Play in the background", "The sound keeps going with the screen off, with controls on the lock screen.",
                        { Store.background }) { Store.background = it },
                )
            },
            Section("Appearance", "How LiteTV looks: theme and sizes.", R.drawable.ic_cat_look) {
                val sizes = listOf("Small", "Medium", "Large")
                listOf(
                    Choice("Theme", "Liquid glass: frosted, see-through panels over a soft colour glow. Classic: plain dark.",
                        listOf("Classic", "Liquid glass"), { Store.theme }) {
                        Store.theme = it
                        recreate() // show the new look right away
                    },
                    Choice("Video size", "Small fits more videos on the screen; large shows bigger pictures.",
                        sizes, { Store.cardSize }) { Store.cardSize = it },
                    Choice("Player buttons", "Size of the buttons shown over a playing video.",
                        sizes, { Store.playerButtons }) { Store.playerButtons = it },
                ) + listOfNotNull(Device.bestMode(this).takeIf { !Device.isTv(this) }?.let { m ->
                    Toggle("${m.refreshRate.roundToInt()} Hz mode",
                        "Asks for your screen's top refresh rate, for smoother scrolling and animations. Uses a little more battery." +
                            if ((getSystemService(POWER_SERVICE) as android.os.PowerManager).isPowerSaveMode) " Battery saver is on, and usually holds the screen at 60 Hz." else "",
                        { Store.highRefresh }) { Store.highRefresh = it; Device.fastestRefresh(this) }
                }, Toggle("Show frame rate", "A small counter: the screen's rate and how many frames LiteTV draws while something moves.",
                    { Store.showFps }) { Store.showFps = it; FrameMeter.update(this) }.takeIf { !Device.isTv(this) })
            },
            Section("Home & recommendations", "What you see on the home screen and in lists.", R.drawable.ic_home) {
                listOf(
                    Toggle("Hide Shorts", "Leaves out vertical Shorts everywhere.", { Store.hideShorts }) { Store.hideShorts = it },
                    Toggle("Hide watched videos", "Videos you finished don't show up again in recommendations.",
                        { Store.hideWatched }) { Store.hideWatched = it },
                    Toggle("Clearer titles and thumbnails", "DeArrow: community-written titles and thumbnails instead of clickbait.",
                        { Store.deArrow }) { Store.deArrow = it },
                    Action("Blocked channels", "Channels you chose \"Don't recommend\" for.",
                        { Store.blockedChannels().size.let { if (it == 0) "None" else "$it" } }) { showBlocked() },
                )
            },
            Section("Profiles", "Everyone gets their own history, subscriptions, playlists and settings.", R.drawable.ic_cat_profile) {
                listOf(
                    Action("Your stats", "How much you watch, days in a row and your top channels.") {
                        startActivity(android.content.Intent(this, StatsActivity::class.java))
                    },
                    Action("Clear stats", "Starts counting from zero.") {
                        confirm("Clear your stats?", "Your history stays.") { dev.litetv.data.WatchClock.clear(); toast("Stats cleared") }
                    },
                    Action("Who's watching", "Switch to another profile.", { Profiles.current().name }) {
                        ProfileUi.pick(this) { updateProfile(); refresh() }
                    },
                    Action("Manage profiles", "Add, rename or delete profiles, including kids profiles.",
                        { "${Profiles.all().size}" }) { ProfileUi.manage(this) { updateProfile(); refresh() } },
                    Action(if (Profiles.hasPin) "Change kids PIN" else "Set kids PIN",
                        "Needed to leave a kids profile or open its settings.",
                        { if (Profiles.hasPin) "Set" else "Not set" }) {
                        val set = { ProfileUi.setPin(this) { refresh() } }
                        if (Store.kids) ProfileUi.askPin(this) { set() } else set()
                    },
                )
            },
            Section("Phone & backup", "Use your phone on the same Wi-Fi as a keyboard-free remote for links, imports and backups.",
                R.drawable.ic_cat_phone) {
                PhoneServer.start()
                val address = PhoneServer.address()
                listOf(
                    Info("Phone page", if (address != null) "Open this in your phone's browser. It works while LiteTV is open."
                    else "No Wi-Fi or Ethernet address found.", { address ?: "Unavailable" }),
                    Info("Code", "Enter it on the phone page once; your phone remembers it.", { Profiles.phoneCode }),
                    Action("Make a new code", "Phones using the old code will need the new one.") {
                        Profiles.newPhoneCode(); toast("New code made"); refresh()
                    },
                    Info("On the phone page you can", "Play a YouTube link on the TV • import subscriptions • download a backup • restore a backup"),
                    Action("Import a file on this TV", "Google Takeout subscriptions.csv / .zip, NewPipe .json, or a LiteTV backup.") {
                        runCatching { pickFile.launch(arrayOf("*/*")) }
                            .onFailure { toast("This TV has no file picker. Use the phone page instead.") }
                    },
                )
            },
            Section("Privacy", "Everything is stored only on this device. Signing in is optional.", R.drawable.ic_cat_privacy) {
                listOf(
                    Action("Clear watch history", "Also resets \"For you\" recommendations.", { "${Store.history().size} videos" }) {
                        confirm("Clear watch history?", "This can't be undone.") { Store.clearHistory(); toast("Watch history cleared"); refresh() }
                    },
                    Action("Clear search history", "Removes recent searches.", { "${Store.recentSearches().size}" }) {
                        Store.clearSearches(); toast("Search history cleared"); refresh()
                    },
                )
            },
            Section("About", "LiteTV: a fast, light YouTube app for TVs.", R.drawable.ic_cat_info) {
                listOf(
                    Info("Version", "", { BuildConfig.VERSION_NAME }),
                    Action("Check for updates", "Updates come from the GitHub releases page.") {
                        lifecycleScope.launch { Updater.checkNow(this@SettingsActivity) }
                    },
                    Info("Source code", "github.com/${BuildConfig.GITHUB_REPO}"),
                    Info("License", "Free software under the GNU GPL v3. Uses NewPipe Extractor, SponsorBlock, Return YouTube Dislike and DeArrow."),
                )
            },
        )
    }

    private fun signIn() {
        var job: kotlinx.coroutines.Job? = null
        // Closing a dialog ourselves mustn't cancel the sign-in. Android reports a dismissal a moment
        // later, so these are set before closing and never reset.
        var gotCode = false
        var finished = false
        val dlg = dev.litetv.ui.GlassAlert.Builder(this).setTitle("Sign in")
            .setMessage("Getting a code from YouTube…")
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { if (!gotCode) job?.cancel() }
            .create()
        dlg.show()
        var waiting: android.app.AlertDialog? = null
        job = lifecycleScope.launch {
            try {
                val code = withContext(Dispatchers.IO) { TvAuth.start() }
                val site = code.verifyUrl.removePrefix("https://").removePrefix("http://").removePrefix("www.")
                gotCode = true; dlg.dismiss()
                val wait = dev.litetv.ui.GlassAlert.Builder(this@SettingsActivity).setTitle("Sign in")
                    .setMessage("On your phone or computer, open\n\n$site\n\nand enter this code:\n\n${code.userCode}\n\nThis screen updates by itself once you're done.")
                    .setNegativeButton("Cancel", null)
                    .setOnDismissListener { if (!finished) job?.cancel() }
                    .create()
                waiting = wait
                wait.show()
                while (System.currentTimeMillis() < code.expiresAt) {
                    kotlinx.coroutines.delay(code.intervalSec * 1000L)
                    if (withContext(Dispatchers.IO) { TvAuth.poll(code) }) {
                        finished = true; wait.dismiss()
                        toast("Signed in" + (TvAuth.accountName?.let { " as $it" } ?: ""))
                        refresh()
                        return@launch
                    }
                }
                finished = true; wait.dismiss()
                toast("The code expired. Try again.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                gotCode = true; finished = true
                runCatching { dlg.dismiss() }; runCatching { waiting?.dismiss() }
                dev.litetv.ui.GlassAlert.Builder(this@SettingsActivity).setTitle("Couldn't sign in")
                    .setMessage(e.message ?: e.javaClass.simpleName)
                    .setPositiveButton("OK", null).show()
            }
        }
    }

    private fun confirm(title: String, msg: String, onYes: () -> Unit) {
        dev.litetv.ui.GlassAlert.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton("Yes") { _, _ -> onYes() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showBlocked() {
        val blocked = Store.blockedChannels()
        if (blocked.isEmpty()) {
            toast("No blocked channels. Long-press a video → \"Don't recommend this channel\".")
            return
        }
        dev.litetv.ui.GlassAlert.Builder(this).setTitle("Select a channel to recommend it again")
            .setItems(blocked.map { it.title }.toTypedArray()) { _, w ->
                Store.setBlocked(blocked[w], false)
                toast("${blocked[w].title} can be recommended again")
                refresh()
            }
            .setPositiveButton("Done", null)
            .show()
    }

    private fun importFromUri(uri: Uri) {
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) { runCatching { contentResolver.openInputStream(uri)!!.use { it.readBytes() } } }
                .getOrElse { toast("Couldn't read the file: ${it.message}"); return@launch }
            if (Backup.isBackup(bytes)) {
                confirm("Restore backup?", "This replaces all history, subscriptions, playlists, profiles and settings on this TV.") {
                    runCatching { Backup.restore(bytes) }
                        .onSuccess { toast("Backup restored"); updateProfile(); refresh() }
                        .onFailure { toast("Restore failed: ${it.message}") }
                }
                return@launch
            }
            val msg = withContext(Dispatchers.IO) {
                runCatching { "Imported ${Importer.import(bytes)} new channels" }.getOrElse { "Import failed: ${it.message}" }
            }
            toast(msg)
        }
    }
}
