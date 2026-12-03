package com.example.ytmandroid

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep

/** Keeps the Rust player's media session and CPU awake while music is playing. */
@Keep
class VoxPlaybackService : Service() {
    private external fun nativeMediaSnapshot(): String?
    private external fun nativeMediaCommand(command: Int, positionMs: Long)
    companion object {
        @Volatile internal var playerVisible = false

        private var activeService: VoxPlaybackService? = null

        internal fun updateWouldInterruptPlayback() = activeService?.playbackRunning == true

        internal fun finishPlaybackTask(context: android.content.Context) {
            // On some launchers Activity teardown arrives before onTaskRemoved.
            val service = activeService
            service?.removePlaybackNotification()
            service?.stopSelf()
            val installed = context.packageManager.getPackageInfo(context.packageName, 0)
            val version = if (android.os.Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
            context.getSharedPreferences("vox-launch", MODE_PRIVATE).edit()
                .putLong("recent-task-version", version).commit()
            context.getSystemService(NotificationManager::class.java)?.apply {
                cancel(RustMusicMediaControls.NOTIFICATION)
                cancel(410)
            }
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private lateinit var controls: RustMusicMediaControls
    private lateinit var wakeLock: PowerManager.WakeLock
    private var retryForegroundAt = 0L
    private var removed = false
    private var playbackRunning = false
    internal var inForeground = false
        private set

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)?.cancel(410)
        wakeLock = requireNotNull(getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Vox:Playback")
            .apply { setReferenceCounted(false) }
        controls = RustMusicMediaControls(this, ::nativeMediaSnapshot, ::nativeMediaCommand)
        activeService = this
        controls.start()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    @Suppress("DEPRECATION", "WakelockTimeout")
    internal fun publishPlaybackNotification(id: Int, notification: Notification, running: Boolean) {
        if (removed) return
        playbackRunning = running
        val manager = requireNotNull(getSystemService(NotificationManager::class.java))
        if (!running) {
            endPlaybackForeground()
            manager.notify(id, notification)
            return
        }
        if (!inForeground && SystemClock.elapsedRealtime() >= retryForegroundAt) {
            retryForegroundAt = SystemClock.elapsedRealtime() + 3000L
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } else {
                    startForeground(id, notification)
                }
                inForeground = true
                wakeLock.acquire()
                return
            } catch (error: RuntimeException) {
                Log.w("VoxPlaybackService", "Could not promote the media service", error)
            }
        }
        manager.notify(id, notification)
    }

    internal fun endPlaybackForeground() {
        if (wakeLock.isHeld) wakeLock.release()
        if (inForeground) {
            stopForeground(STOP_FOREGROUND_DETACH)
            inForeground = false
        }
        retryForegroundAt = 0L
    }

    private fun removePlaybackNotification() {
        if (removed) return
        removed = true
        // Clean the system notification before ending the activity's process.
        if (inForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        getSystemService(NotificationManager::class.java)?.cancel(RustMusicMediaControls.NOTIFICATION)
        endPlaybackForeground()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // The Android event loop is process-scoped. Swiping Vox away ends the
        // playback task, so the next launch must start with a fresh native loop.
        finishPlaybackTask(this)
    }

    override fun onDestroy() {
        if (activeService === this) activeService = null
        endPlaybackForeground()
        controls.close()
        super.onDestroy()
    }
}
