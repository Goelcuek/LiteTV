package dev.litetv.ui

import android.app.Activity
import android.app.AlertDialog
import android.widget.Toast
import dev.litetv.data.Card
import dev.litetv.data.Store
import dev.litetv.player.PlayerActivity

/** Shared click / long-press behaviour for cards on every screen. */
object Nav {
    fun open(a: Activity, c: Card) {
        when (c.type) {
            Card.CHANNEL -> a.startActivity(ChannelActivity.intent(a, c.url, c.title))
            Card.PLAYLIST -> a.startActivity(PlaylistActivity.intent(a, c.url, c.title))
            else -> {
                if (Store.showDetails) a.startActivity(DetailsActivity.intent(a, c.url, c.title)) else play(a, c)
            }
        }
    }

    fun play(a: Activity, c: Card) = a.startActivity(PlayerActivity.intent(a, c.url, c.title))

    fun openChannel(a: Activity, c: Card) {
        val url = c.channelUrl ?: return
        a.startActivity(ChannelActivity.intent(a, url, c.channelName))
    }

    /** Long-press menu. [onChanged] is called when a list the screen shows may have changed. */
    fun menu(a: Activity, c: Card, onChanged: () -> Unit = {}) {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        when (c.type) {
            Card.VIDEO -> {
                actions += "Play" to { play(a, c) }
                actions += "Play from start" to { a.startActivity(PlayerActivity.intent(a, c.url, c.title, fromStart = true)) }
                actions += "Details" to { a.startActivity(DetailsActivity.intent(a, c.url, c.title)) }
                if (c.channelUrl != null) actions += "Go to channel" to { openChannel(a, c) }
                val later = Store.isLater(c.url)
                actions += (if (later) "Remove from Watch later" else "Save to Watch later") to {
                    Store.setLater(c, !later)
                    Toast.makeText(a, if (later) "Removed from Watch later" else "Saved to Watch later", Toast.LENGTH_SHORT).show()
                    onChanged()
                }
                if (Store.history().any { it.url == c.url }) actions += "Remove from history" to {
                    Store.removeHistory(c.url); onChanged()
                }
            }
            Card.CHANNEL -> {
                actions += "Open channel" to { open(a, c) }
                val sub = Store.isSubscribed(c.url)
                actions += (if (sub) "Unsubscribe" else "Subscribe") to {
                    Store.setSubscribed(c, !sub); onChanged()
                }
            }
            Card.PLAYLIST -> {
                actions += "Open playlist" to { open(a, c) }
                if (c.channelUrl != null) actions += "Go to channel" to { openChannel(a, c) }
            }
        }
        AlertDialog.Builder(a)
            .setTitle(c.title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, w -> actions[w].second() }
            .show()
    }
}
