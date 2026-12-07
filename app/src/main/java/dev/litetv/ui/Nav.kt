package dev.litetv.ui

import android.app.Activity
import dev.litetv.data.Card
import dev.litetv.player.PlayerActivity

/** Shared click behaviour for cards on every screen. */
object Nav {
    fun open(a: Activity, c: Card) {
        if (c.type == Card.CHANNEL) {
            a.startActivity(ChannelActivity.intent(a, c.url, c.title))
        } else {
            a.startActivity(PlayerActivity.intent(a, c.url, c.title))
        }
    }

    /** Long-press on a video jumps to its channel. */
    fun openChannel(a: Activity, c: Card) {
        val url = c.channelUrl ?: return
        if (c.type == Card.CHANNEL) return open(a, c)
        a.startActivity(ChannelActivity.intent(a, url, c.channelName))
    }
}
