package dev.litetv.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import dev.litetv.R

/**
 * Phones: keeps the sound playing with the screen off or another app in front. The player stays in
 * its activity; this only tells Android that playback is going on, with the usual media controls.
 */
class PlaybackService : Service() {
    interface Host {
        val session: MediaSession?
        val title: String
        val channel: String
        val playing: Boolean
        val open: PendingIntent
        fun toggle()
        fun next()
        /** The controls were swiped away. */
        fun stopped()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        current = this
        val h = host
        when (intent?.action) {
            TOGGLE -> h?.toggle()
            NEXT -> h?.next()
            STOP -> h?.stopped()
        }
        if (host == null) {
            // Android insists on a notification once a foreground start was requested.
            runCatching { foreground(plain()) }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        show()
        return START_NOT_STICKY
    }

    private fun show() {
        val h = host ?: return
        runCatching { foreground(build(h)) }
        // Paused: the controls stay, but can be swiped away.
        if (!h.playing) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
    }

    private fun foreground(n: android.app.Notification) = ServiceCompat.startForeground(
        this, ID, n, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
    )

    private fun action(name: String) = PendingIntent.getService(
        this, name.hashCode(), Intent(this, PlaybackService::class.java).setAction(name),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun builder() = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_play)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)

    private fun plain() = builder().setContentTitle("LiteTV").build()

    private fun build(h: Host) = builder()
        .setContentTitle(h.title)
        .setContentText(h.channel)
        .setContentIntent(h.open)
        .setDeleteIntent(action(STOP))
        .setOngoing(h.playing)
        .addAction(
            if (h.playing) androidx.media3.ui.R.drawable.exo_icon_pause else androidx.media3.ui.R.drawable.exo_icon_play,
            if (h.playing) "Pause" else "Play", action(TOGGLE))
        .addAction(androidx.media3.ui.R.drawable.exo_icon_next, "Next", action(NEXT))
        .apply { h.session?.let { setStyle(MediaStyleNotificationHelper.MediaStyle(it).setShowActionsInCompactView(0, 1)) } }
        .build()

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW))
        }
    }

    companion object {
        private const val ID = 7
        private const val CHANNEL = "playback"
        private const val TOGGLE = "toggle"
        private const val NEXT = "next"
        private const val STOP = "stop"
        private var host: Host? = null
        private var current: PlaybackService? = null

        /** False if Android doesn't allow it right now. */
        fun start(c: Context, h: Host): Boolean {
            host = h
            return runCatching { ContextCompat.startForegroundService(c, Intent(c, PlaybackService::class.java)) }
                .onFailure { host = null }.isSuccess
        }

        /** Playing/paused or the video changed. */
        fun update() { current?.show() }

        fun stop(c: Context) {
            if (host == null) return
            host = null
            current?.let { ServiceCompat.stopForeground(it, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            runCatching { (c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(ID) }
            // Not stopService() before the service came up: Android would report a crash.
            if (current != null) c.stopService(Intent(c, PlaybackService::class.java))
        }
    }
}
