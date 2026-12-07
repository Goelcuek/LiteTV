package dev.litetv.tv

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.tvprovider.media.tv.PreviewChannel
import androidx.tvprovider.media.tv.PreviewChannelHelper
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Store
import dev.litetv.player.PlayerActivity
import dev.litetv.ui.MainActivity
import org.json.JSONArray

/**
 * Android TV launcher integration (Android 8+ on TV devices only):
 *  - a "LiteTV" row on the home screen with recommended videos,
 *  - "Continue watching" entries in the system Watch Next row (also shown by Google TV).
 * Every call is best-effort: launchers differ a lot, so failures are logged and ignored.
 */
object TvHome {
    private const val TAG = "TvHome"

    private fun supported(ctx: Context) = Build.VERSION.SDK_INT >= 26 &&
        ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    private fun playUri(ctx: Context, c: Card): Uri =
        Uri.parse(PlayerActivity.intent(ctx, c.url, c.title).toUri(Intent.URI_INTENT_SCHEME))

    private fun logo(ctx: Context): Bitmap {
        val d = ContextCompat.getDrawable(ctx, R.drawable.ic_launcher)!!
        val b = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.TRANSPARENT)
        d.setBounds(0, 0, 160, 160)
        d.draw(c)
        return b
    }

    /** Replaces the programs of our home-screen channel. Blocking; call off the main thread. */
    fun publishChannel(ctx: Context, cards: List<Card>) {
        if (!supported(ctx) || cards.isEmpty()) return
        runCatching {
            val helper = PreviewChannelHelper(ctx)
            var id = Store.getLong("tv_channel_id", -1)
            if (id != -1L && helper.getPreviewChannel(id) == null) id = -1
            if (id == -1L) {
                val channel = PreviewChannel.Builder()
                    .setDisplayName("LiteTV")
                    .setAppLinkIntentUri(Uri.parse(Intent(ctx, MainActivity::class.java).toUri(Intent.URI_INTENT_SCHEME)))
                    .setLogo(logo(ctx))
                    .build()
                id = helper.publishDefaultChannel(channel)
                Store.putLong("tv_channel_id", id)
            }
            // Remove old programs, then add the new ones.
            val old = Store.getJson("tv_programs").optJSONArray("ids") ?: JSONArray()
            for (i in 0 until old.length()) runCatching { helper.deletePreviewProgram(old.getLong(i)) }
            val ids = JSONArray()
            cards.filter { it.type == Card.VIDEO }.take(15).forEachIndexed { i, c ->
                val p = PreviewProgram.Builder()
                    .setChannelId(id)
                    .setType(TvContractCompat.PreviewProgramColumns.TYPE_CLIP)
                    .setTitle(c.title)
                    .setDescription(c.note.ifEmpty { c.subtitle })
                    .setPosterArtUri(Uri.parse(c.thumb ?: ""))
                    .setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9)
                    .setIntentUri(playUri(ctx, c))
                    .setInternalProviderId(c.url)
                    .setDurationMillis((c.duration.coerceAtLeast(0) * 1000).toInt())
                    .setWeight(1000 - i)
                    .build()
                ids.put(helper.publishPreviewProgram(p))
            }
            Store.putJson("tv_programs", org.json.JSONObject().put("ids", ids))
        }.onFailure { Log.w(TAG, "publishChannel failed", it) }
    }

    /** Adds/updates (or removes, when finished) a Watch Next "continue watching" entry. */
    fun updateWatchNext(ctx: Context, c: Card, positionMs: Long) {
        if (!supported(ctx)) return
        runCatching {
            val map = Store.getJson("tv_watchnext")
            val existing = if (map.has(c.url)) map.getLong(c.url) else -1L
            val durMs = c.duration * 1000
            val finished = durMs <= 0 || positionMs < 30_000 || positionMs > durMs * 0.95
            if (finished) {
                if (existing != -1L) {
                    ctx.contentResolver.delete(TvContractCompat.buildWatchNextProgramUri(existing), null, null)
                    map.remove(c.url)
                    Store.putJson("tv_watchnext", map)
                }
                return
            }
            val p = WatchNextProgram.Builder()
                .setType(TvContractCompat.PreviewProgramColumns.TYPE_CLIP)
                .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                .setLastEngagementTimeUtcMillis(System.currentTimeMillis())
                .setLastPlaybackPositionMillis(positionMs.toInt())
                .setDurationMillis(durMs.toInt())
                .setTitle(c.title)
                .setDescription(c.channelName ?: "")
                .setPosterArtUri(Uri.parse(c.thumb ?: ""))
                .setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9)
                .setIntentUri(playUri(ctx, c))
                .setInternalProviderId(c.url)
                .build()
            val helper = PreviewChannelHelper(ctx)
            if (existing != -1L && helper.getWatchNextProgram(existing) != null) {
                helper.updateWatchNextProgram(p, existing)
            } else {
                val id = helper.publishWatchNextProgram(p)
                if (id > 0) {
                    map.put(c.url, id)
                    // Keep the map small.
                    if (map.length() > 30) map.remove(map.keys().next())
                    Store.putJson("tv_watchnext", map)
                }
            }
        }.onFailure { Log.w(TAG, "updateWatchNext failed", it) }
    }

    @Suppress("unused")
    private fun idFromUri(u: Uri?) = u?.let { ContentUris.parseId(it) } ?: -1
}
