package dev.litetv.data

import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Counts the time spent watching, per day and per channel, for "Your stats". Stays on the device. */
object WatchClock {
    private const val STEP_S = 5
    private val main = Handler(Looper.getMainLooper())
    private var player: Player? = null
    private var channel: () -> String? = { null }
    private var unsaved = 0
    private var unsavedFor: String? = null

    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (p.isPlaying) {
                val c = channel()
                if (c != unsavedFor) flush()
                unsavedFor = c
                unsaved += STEP_S
                if (unsaved >= 60) flush()
            }
            main.postDelayed(this, STEP_S * 1000L)
        }
    }

    fun follow(p: Player, channelName: () -> String?) {
        flush()
        player = p
        channel = channelName
        main.removeCallbacks(tick)
        main.postDelayed(tick, STEP_S * 1000L)
    }

    fun stop(p: Player) {
        if (player !== p) return
        flush()
        player = null
        main.removeCallbacks(tick)
    }

    private fun flush() {
        if (unsaved > 0) add(Date(), unsavedFor, unsaved)
        unsaved = 0
    }

    // ---- storage ----

    private fun key(d: Date) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(d)

    fun add(day: Date, channelName: String?, seconds: Int) {
        val days = Store.getJson("watch_days")
        val k = key(day)
        days.put(k, days.optInt(k) + seconds)
        // Keep about a year.
        days.keys().asSequence().toList().sorted().dropLast(400).forEach { days.remove(it) }
        Store.putJson("watch_days", days)
        if (channelName.isNullOrBlank()) return
        val ch = Store.getJson("watch_channels")
        ch.put(channelName, ch.optInt(channelName) + seconds)
        if (ch.length() > 300) {
            ch.keys().asSequence().toList().sortedBy { ch.optInt(it) }.take(100).forEach { ch.remove(it) }
        }
        Store.putJson("watch_channels", ch)
    }

    fun clear() {
        unsaved = 0
        Store.putJson("watch_days", JSONObject())
        Store.putJson("watch_channels", JSONObject())
    }

    class Stats(
        /** Seconds per day, oldest first, today last. */
        val week: List<Pair<Date, Int>>,
        val lastWeek: Int,
        val total: Int,
        /** Days in a row with something watched, up to today (or yesterday). */
        val streak: Int,
        val channels: List<Pair<String, Int>>,
    )

    fun stats(now: Date = Date()): Stats {
        flush()
        val days = Store.getJson("watch_days")
        fun ago(n: Int): Date = Calendar.getInstance().apply { time = now; add(Calendar.DAY_OF_YEAR, -n) }.time
        fun on(n: Int) = days.optInt(key(ago(n)))
        var streak = 0
        var n = if (on(0) > 0) 0 else 1
        while (on(n) > 0) { streak++; n++ }
        val ch = Store.getJson("watch_channels")
        return Stats(
            week = (6 downTo 0).map { ago(it) to on(it) },
            lastWeek = (7..13).sumOf { on(it) },
            total = days.keys().asSequence().sumOf { days.optInt(it) },
            streak = streak,
            channels = ch.keys().asSequence().map { it to ch.optInt(it) }.sortedByDescending { it.second }.take(5).toList(),
        )
    }

    /** 4320 → "1 h 12 min" */
    fun label(seconds: Int): String {
        val m = seconds / 60
        return when {
            seconds in 1..59 -> "under a minute"
            m < 60 -> "$m min"
            m % 60 == 0 -> "${m / 60} h"
            else -> "${m / 60} h ${m % 60} min"
        }
    }
}
