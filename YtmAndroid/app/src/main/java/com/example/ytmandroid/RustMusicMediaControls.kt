package com.example.ytmandroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.util.UUID
import java.net.URL
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/** Exposes the Rust player's current track to the notification shade and lock screen. */
@Suppress("DEPRECATION")
internal class RustMusicMediaControls(
    private val service: VoxPlaybackService,
    private val snapshot: () -> String?,
    private val transport: (Int, Long) -> Unit
) {
    private data class Track(
        val id: String,
        val title: String,
        val artist: String,
        val duration: Long,
        val artworkUrl: String?
    )

    private val handler = Handler(Looper.getMainLooper())
    private val manager = requireNotNull(service.getSystemService(NotificationManager::class.java))
    private val session = MediaSession(service, "Vox")
    private val executor = Executors.newSingleThreadExecutor()
    private val action = service.packageName + ".RUST_MUSIC_TRANSPORT." + UUID.randomUUID().toString()
    private var current: Track? = null
    private var artwork: Bitmap? = null
    private var artworkUrl: String? = null
    private var state = PlaybackState.STATE_NONE
    private var closed = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == action) {
                val button = intent.getIntExtra(EXTRA_COMMAND, -1)
                if (button in PLAY..NEXT) command(button)
            }
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            if (!closed) handler.postDelayed(this, if (isRunning()) 200L else 500L)
        }
    }

    fun start() {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Music playback", NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = command(PLAY)
            override fun onPause() = command(PAUSE)
            override fun onSkipToPrevious() = command(PREVIOUS)
            override fun onSkipToNext() = command(NEXT)
            override fun onSeekTo(pos: Long) = command(SEEK, pos)
        }, handler)
        session.setSessionActivity(openApp())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            service.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        } else {
            service.registerReceiver(receiver, IntentFilter(action))
        }
        handler.post(poll)
    }

    private fun command(button: Int, position: Long = 0L) {
        if (current != null) transport(button, position)
    }

    private fun openApp(): PendingIntent {
        val intent = Intent(service, YtmNativeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(service, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun refresh() {
        val json = snapshot()?.let(::JSONObject)
        if (json == null) {
            if (current != null) {
                current = null
                artwork = null
                artworkUrl = null
                state = PlaybackState.STATE_NONE
                session.isActive = false
                service.endPlaybackForeground()
                manager.cancel(NOTIFICATION)
            }
            return
        }

        val duration = json.optLong("measured_duration_ms", 0L).takeIf { it > 0L }
            ?: json.getLong("duration_ms")
        val track = Track(
            json.getString("id"), json.getString("title"), json.getString("artist"), duration,
            if (json.isNull("artwork_url")) null else json.getString("artwork_url")
        )
        val nextState = when {
            json.getBoolean("buffering") -> PlaybackState.STATE_BUFFERING
            json.getBoolean("playing") -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        val trackChanged = current != track
        val stateChanged = state != nextState
        current = track
        state = nextState

        if (artworkUrl != track.artworkUrl) {
            artwork = null
            artworkUrl = track.artworkUrl
            track.artworkUrl?.let(::loadArtwork)
        }
        if (trackChanged) setMetadata(track)

        var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SKIP_TO_NEXT
        if (duration > 0L) actions = actions or PlaybackState.ACTION_SEEK_TO
        val position = json.getLong("position_ms")
        session.setPlaybackState(PlaybackState.Builder().setActions(actions)
            .setState(state, position, if (state == PlaybackState.STATE_PLAYING) 1f else 0f,
                SystemClock.elapsedRealtime())
            .build())

        if (!session.isActive) session.isActive = true
        val ongoing = isRunning() || VoxPlaybackService.playerVisible
        if (trackChanged || stateChanged || ongoing != wasOngoing || (isRunning() && !service.inForeground)) notifyPlayback(track)
    }

    private fun setMetadata(track: Track) {
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, track.id)
            .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, track.duration)
        artwork?.let {
            builder.putBitmap(MediaMetadata.METADATA_KEY_ART, it)
            builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it)
        }
        session.setMetadata(builder.build())
    }

    private fun loadArtwork(url: String) {
        executor.execute {
            val bitmap = runCatching {
                val connection = URL(url).openConnection() as HttpsURLConnection
                try {
                    connection.connectTimeout = 5000
                    connection.readTimeout = 5000
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
                    connection.inputStream.use { stream ->
                        BitmapFactory.decodeStream(stream)?.let { decoded ->
                            val edge = minOf(decoded.width, decoded.height)
                            val square = Bitmap.createBitmap(decoded, (decoded.width - edge) / 2,
                                (decoded.height - edge) / 2, edge, edge)
                            if (edge > 512) Bitmap.createScaledBitmap(square, 512, 512, true) else square
                        }
                    }
                } finally {
                    connection.disconnect()
                }
            }.getOrNull()
            handler.post {
                val track = current
                if (!closed && track != null && track.artworkUrl == url && bitmap != null) {
                    artwork = bitmap
                    setMetadata(track)
                    notifyPlayback(track)
                }
            }
        }
    }

    private var wasOngoing = false

    private fun isRunning() = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING

    private fun notifyPlayback(track: Track) {
        val running = isRunning()
        val ongoing = running || VoxPlaybackService.playerVisible
        wasOngoing = ongoing
        val notification = Notification.Builder(service, CHANNEL)
            .setSmallIcon(R.drawable.ic_rust_music_notification)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setContentTitle(track.title)
            .setContentText(track.artist)
            .setContentIntent(openApp())
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(ongoing)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setColorized(false)
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken)
                .setShowActionsInCompactView(0, 1, 2))
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous,
                "Previous", transportIntent(PREVIOUS)).build())
            .addAction(Notification.Action.Builder(
                if (running) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (running) "Pause" else "Play", transportIntent(if (running) PAUSE else PLAY)).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_next,
                "Next", transportIntent(NEXT)).build())
        artwork?.let { notification.setLargeIcon(it) }
        service.publishPlaybackNotification(NOTIFICATION, notification.build(), running)
    }

    private fun transportIntent(command: Int): PendingIntent {
        val intent = Intent(action).setPackage(service.packageName).putExtra(EXTRA_COMMAND, command)
        return PendingIntent.getBroadcast(service, command, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun close() {
        closed = true
        handler.removeCallbacks(poll)
        service.unregisterReceiver(receiver)
        manager.cancel(NOTIFICATION)
        session.release()
        executor.shutdownNow()
    }

    companion object {
        const val CHANNEL = "rust-music-media-controls"
        const val NOTIFICATION = 409
        const val EXTRA_COMMAND = "command"
        const val PLAY = 0
        const val PAUSE = 1
        const val PREVIOUS = 2
        const val NEXT = 3
        const val SEEK = 4
    }
}
