package dev.litetv.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import dev.litetv.data.Card
import dev.litetv.data.Store
import dev.litetv.player.PlayerActivity

/** Shared click / long-press behaviour for cards on every screen. */
object Nav {
    /** Local (on-TV) playlists are cards with this URL prefix. */
    const val LOCAL_PLAYLIST = "litetv:playlist/"

    fun localPlaylistCard(name: String): Card {
        val items = Store.playlist(name)
        return Card(
            Card.PLAYLIST, LOCAL_PLAYLIST + name, name,
            subtitle = "${items.size} videos • on this TV",
            thumb = items.firstOrNull()?.thumb,
        )
    }

    fun open(a: Activity, c: Card) {
        when (c.type) {
            Card.CHANNEL -> a.startActivity(ChannelActivity.intent(a, c.url, c.title))
            Card.PLAYLIST -> a.startActivity(PlaylistActivity.intent(a, c.url, c.title))
            else -> play(a, c)
        }
    }

    /** The picture that was tapped; the next screen grows out of it. */
    var from: android.view.View? = null

    private fun grow(): android.os.Bundle? {
        val v = from?.takeIf { it.isAttachedToWindow && it.width > 0 }
        from = null
        if (v == null || !v.isInTouchMode) return null
        return android.app.ActivityOptions.makeScaleUpAnimation(v, 0, 0, v.width, v.height).toBundle()
    }

    fun play(a: Activity, c: Card) {
        if (c.short && !Store.kids && Device.isPhone(a)) shorts(a, listOf(c), 0)
        else a.startActivity(PlayerActivity.intent(a, c.url, c.title), grow())
    }

    fun shorts(a: Activity, cards: List<Card>, index: Int) = dev.litetv.player.ShortsActivity.open(a, cards, index, grow())

    fun openChannel(a: Activity, c: Card) {
        val url = c.channelUrl ?: return
        a.startActivity(ChannelActivity.intent(a, url, c.channelName))
    }

    private fun toast(a: Activity, s: String) = Toast.makeText(a, s, Toast.LENGTH_SHORT).show()

    /**
     * Long-press menu. [onChanged] is called when a list the screen shows may have changed;
     * [extra] adds screen-specific actions at the top.
     */
    fun menu(
        a: Activity, c: Card,
        extra: List<Pair<String, () -> Unit>> = emptyList(),
        onChanged: () -> Unit = {},
    ) {
        val actions = ArrayList<Pair<String, () -> Unit>>(extra)
        when {
            c.type == Card.VIDEO -> {
                actions += "Play" to { play(a, c) }
                actions += "Play from start" to { a.startActivity(PlayerActivity.intent(a, c.url, c.title, fromStart = true)) }
                actions += "Details" to { a.startActivity(DetailsActivity.intent(a, c.url, c.title)) }
                if (c.channelUrl != null) actions += "Go to channel" to { openChannel(a, c) }
                val later = Store.isLater(c.url)
                actions += (if (later) "Remove from Watch later" else "Save to Watch later") to {
                    Store.setLater(c, !later)
                    toast(a, if (later) "Removed from Watch later" else "Saved to Watch later")
                    onChanged()
                }
                actions += "Add to playlist…" to { addToPlaylist(a, c, onChanged) }
                val watched = c.url in Store.watched()
                actions += (if (watched) "Mark as not watched" else "Mark as watched") to {
                    Store.setWatched(c.url, !watched)
                    toast(a, if (watched) "Marked as not watched" else "Marked as watched")
                    onChanged()
                }
                if (Store.history().any { it.url == c.url }) actions += "Remove from history" to {
                    Store.removeHistory(c.url); onChanged()
                }
                if (c.channelUrl != null && !Store.kids) actions += "Don't recommend this channel" to {
                    blockChannel(a, Card(Card.CHANNEL, c.channelUrl, c.channelName ?: "Channel", channelUrl = c.channelUrl, channelName = c.channelName), onChanged)
                }
            }
            c.type == Card.CHANNEL -> {
                actions += "Open channel" to { open(a, c) }
                val sub = Store.isSubscribed(c.url)
                actions += (if (sub) "Unsubscribe" else "Subscribe") to {
                    Store.setSubscribed(c, !sub); onChanged()
                }
                if (!Store.kids) {
                    val blocked = c.url in Store.blockedUrls()
                    actions += (if (blocked) "Recommend this channel again" else "Don't recommend this channel") to {
                        if (blocked) { Store.setBlocked(c, false); toast(a, "OK, it can be recommended again"); onChanged() }
                        else blockChannel(a, c, onChanged)
                    }
                }
            }
            c.url.startsWith(LOCAL_PLAYLIST) -> {
                val name = c.url.removePrefix(LOCAL_PLAYLIST)
                actions += "Open playlist" to { open(a, c) }
                actions += "Play all" to {
                    val urls = Store.playlist(name).map { it.url }
                    if (urls.isNotEmpty()) a.startActivity(PlayerActivity.queueIntent(a, urls, 0))
                }
                actions += "Rename" to {
                    askText(a, "Rename playlist", name) { n ->
                        if (n != name && n !in Store.playlistNames()) { Store.renamePlaylist(name, n); onChanged() }
                    }
                }
                actions += "Delete playlist" to {
                    dev.litetv.ui.GlassAlert.Builder(a).setTitle("Delete \"$name\"?")
                        .setPositiveButton("Delete") { _, _ -> Store.deletePlaylist(name); onChanged() }
                        .setNegativeButton("Cancel", null).show()
                }
            }
            else -> {
                actions += "Open playlist" to { open(a, c) }
                if (c.channelUrl != null) actions += "Go to channel" to { openChannel(a, c) }
            }
        }
        dev.litetv.ui.GlassAlert.Builder(a)
            .setTitle(c.title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, w -> actions[w].second() }
            .show()
    }

    private fun blockChannel(a: Activity, ch: Card, onChanged: () -> Unit) {
        Store.setBlocked(ch, true)
        toast(a, "You won't be recommended ${ch.title} any more (Settings → Blocked channels to undo)")
        onChanged()
    }

    fun addToPlaylist(a: Activity, c: Card, onChanged: () -> Unit = {}) {
        val names = Store.playlistNames()
        val labels = listOf("＋ New playlist…") + names
        dev.litetv.ui.GlassAlert.Builder(a).setTitle("Add to playlist")
            .setItems(labels.toTypedArray()) { _, w ->
                if (w == 0) {
                    askText(a, "New playlist", "") { n ->
                        Store.createPlaylist(n)
                        Store.addToPlaylist(n, c)
                        toast(a, "Added to \"$n\"")
                        onChanged()
                    }
                } else {
                    val n = names[w - 1]
                    toast(a, if (Store.addToPlaylist(n, c)) "Added to \"$n\"" else "Already in \"$n\"")
                    onChanged()
                }
            }.show()
    }

    fun askText(a: Activity, title: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(a).apply {
            setText(initial)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSelection(initial.length)
        }
        dev.litetv.ui.GlassAlert.Builder(a).setTitle(title).setView(input)
            .setPositiveButton("OK") { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onOk) }
            .setNegativeButton("Cancel", null)
            .show()
        input.requestFocus()
    }
}
