package com.example.ytmandroid

import android.Manifest
import android.animation.ValueAnimator
import android.app.NativeActivity
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.Keep
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@Keep
@Suppress("DEPRECATION")
class YtmNativeActivity : NativeActivity() {
    private external fun nativeRecognitionPermission(granted: Boolean)
    private external fun nativeRecognitionRate(id: Int, rate: Int)
    private external fun nativeRecognitionAudio(id: Int, samples: ShortArray, count: Int)
    private external fun nativeClearMedia()
    private external fun nativeOpenPlayback()
    private external fun nativeReset()
    private external fun nativeSetInsets(left: Int, top: Int, right: Int, bottom: Int)
    private external fun nativeBack(): Boolean
    private external fun nativeAttachGoogle()
    private external fun nativeDetachGoogle()
    private external fun nativeVoxState(payload: String)
    private external fun nativeClearVox()
    private external fun nativeVoxCountry(country: String)
    private external fun nativeVoxVersion(version: String)
    private external fun nativeVoxLightDevice(lowRam: Boolean)

    private lateinit var voxAccount: VoxAccount

    private val micSession = AtomicInteger(0)
    private val micExecutor = Executors.newSingleThreadExecutor()
    private val exportExecutor = Executors.newSingleThreadExecutor()
    private var requestingMic = false
    private var immersive = false
    private var backCallback: OnBackInvokedCallback? = null

    private var launchOverlay: View? = null
    private var launchAnimator: ValueAnimator? = null
    private var launchAudio: MediaPlayer? = null
    private var launchWindow: android.app.Dialog? = null
    private var fullLaunchPending = false
    private var returningToApp = false
    private var activityResumed = false

    private fun showVoxLaunchAnimation(full: Boolean) {
        clearVoxLaunchAnimation()
        val overlay = VoxLaunchArtwork(full)
        overlay.setBackgroundColor(Color.rgb(12, 15, 25))
        overlay.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        overlay.isClickable = full
        if (full) overlay.setBackgroundColor(Color.BLACK)
        launchOverlay = overlay
        overlay.elevation = 24f * resources.displayMetrics.density
        if (full) {
            launchWindow = android.app.Dialog(this).apply {
                setCancelable(false)
                setContentView(overlay)
                window?.apply {
                    setBackgroundDrawableResource(android.R.color.transparent)
                    addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
                    clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                }
                show()
                window?.setLayout(-1, -1)
            }
        } else {
            addContentView(overlay, android.view.ViewGroup.LayoutParams(-1, -1))
            overlay.bringToFront()
        }

        fun play() {
            if (launchOverlay !== overlay) return
            if (full) startVoxLaunchAudio()
            launchAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (full) 5000L else 260L
                interpolator = LinearInterpolator()
                addUpdateListener { animator ->
                    val progress = animator.animatedFraction
                    if (full) {
                        overlay.progress = progress
                        val intro = smooth(progress * 5f)
                        overlay.setBackgroundColor(Color.rgb(
                            (12f * intro).toInt(), (15f * intro).toInt(), (25f * intro).toInt()
                        ))
                        overlay.alpha = 1f - smooth(progress * 5f - 4f)
                        overlay.invalidate()
                    } else {
                        overlay.alpha = 1f - progress
                    }
                    if (progress >= 1f) {
                        if (full) {
                            fullLaunchPending = false
                            coldLaunchComplete = true
                        }
                        clearVoxLaunchAnimation()
                        if (full && activityResumed) VoxUpdater.resume(this@YtmNativeActivity)
                    }
                }
            }
            launchAnimator?.start()
        }

        overlay.postOnAnimation { play() }
    }

    private fun startVoxLaunchAudio() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        if (audio.ringerMode != AudioManager.RINGER_MODE_NORMAL ||
            audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 ||
            VoxPlaybackService.updateWouldInterruptPlayback()) return
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        launchAudio = runCatching {
            MediaPlayer.create(this, R.raw.vox_splash_sfx, attributes, 0)
        }.getOrNull() ?: runCatching {
            MediaPlayer.create(this, R.raw.vox_splash_sfx)
        }.getOrNull()
        launchAudio?.let { player ->
            runCatching { player.start() }.onFailure { stopVoxLaunchAudio() }
        }
    }

    private fun stopVoxLaunchAudio() {
        launchAudio?.release()
        launchAudio = null
    }

    private fun smooth(value: Float): Float {
        val t = value.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun clearVoxLaunchAnimation() {
        stopVoxLaunchAudio()
        launchAnimator?.removeAllUpdateListeners()
        launchAnimator?.cancel()
        launchAnimator = null
        launchWindow?.dismiss()
        launchWindow = null
        launchOverlay?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        launchOverlay = null
    }

    private inner class VoxLaunchArtwork(private val full: Boolean) : View(this@YtmNativeActivity) {
        private val logo = BitmapFactory.decodeResource(resources, R.drawable.vox_splash_logo)
        private val bounds = RectF()
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val revealPaint = Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        private val shinePaint = Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        }
        var progress = 0f

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val span = minOf(w * (if (full) 0.64f else 0.30f), h * 0.82f, 300f * resources.displayMetrics.density)
            val logoHeight = span * logo.height / logo.width
            bounds.set((w - span) / 2f, (h - logoHeight) / 2f, (w + span) / 2f, (h + logoHeight) / 2f)
        }

        override fun onDraw(canvas: Canvas) {
            if (!full) {
                canvas.drawBitmap(logo, null, bounds, bitmapPaint)
                return
            }
            val seconds = progress * 5f
            val revealed = smooth((seconds - 2f) / 2f)
            if (revealed == 0f || bounds.isEmpty) return
            if (revealed >= 1f) {
                canvas.drawBitmap(logo, null, bounds, bitmapPaint)
                return
            }
            val edge = bounds.width() * 0.055f
            val front = bounds.left - edge + (bounds.width() + 2f * edge) * revealed
            val layer = canvas.saveLayer(bounds, null)
            canvas.drawBitmap(logo, null, bounds, bitmapPaint)
            shinePaint.shader = LinearGradient(
                front - edge * 4f, 0f, front, 0f,
                intArrayOf(Color.TRANSPARENT, Color.argb((105f * smooth((4f - seconds) / 0.35f)).toInt(), 244, 248, 255), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
            canvas.drawRect(bounds, shinePaint)
            revealPaint.shader = LinearGradient(
                front - edge, 0f, front + edge, 0f,
                Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            canvas.drawRect(bounds, revealPaint)
            canvas.restoreToCount(layer)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        nativeReset()
        nativeOpenPlayback()
        val phone = getSystemService(android.telephony.TelephonyManager::class.java)
        val locale = resources.configuration.locales[0]
        val country = sequenceOf(
            runCatching { phone?.simCountryIso }.getOrNull(),
            locale.country.takeUnless { it == "US" },
            runCatching { phone?.networkCountryIso }.getOrNull(),
            if (locale.language in listOf("fil", "tl") || java.util.TimeZone.getDefault().id == "Asia/Manila") "PH" else null,
            locale.country
        ).filterNotNull().firstOrNull { it.length == 2 }.orEmpty()
        nativeVoxCountry(country.uppercase(java.util.Locale.ROOT))
        val memory = getSystemService(android.app.ActivityManager::class.java)
        nativeVoxLightDevice(memory?.let { it.isLowRamDevice || it.memoryClass <= 192 } ?: false)
        val installedPackage = packageManager.getPackageInfo(packageName, 0)
        nativeVoxVersion(installedPackage.versionName.orEmpty())
        super.onCreate(savedInstanceState)
        val startup = getSharedPreferences("vox-launch", MODE_PRIVATE)
        val version = if (Build.VERSION.SDK_INT >= 28) installedPackage.longVersionCode else installedPackage.versionCode.toLong()
        val recentTask = startup.getLong("recent-task-version", -1L) == version
        val now = System.currentTimeMillis()
        val lastStarted = startup.getLong("last-start-time", 0L)
        val rapidRestart = startup.getLong("last-start-version", -1L) == version &&
            now - lastStarted in 0L..90_000L
        startup.edit().putLong("last-start-version", version).putLong("last-start-time", now).apply()
        fullLaunchPending = !coldLaunchComplete && !recentTask && !rapidRestart && savedInstanceState == null
        coldLaunchComplete = true
        returningToApp = recentTask || rapidRestart || savedInstanceState != null
        Log.i("YtmNativeActivity", "System navigation bridge active")
        nativeAttachGoogle()
        nativeClearVox()
        voxAccount = VoxAccount(this, ::nativeVoxState)
        voxAccount.restore()
        receiveVoxIntent(intent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportExecutor.execute(::exportExistingDownloads)
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
            window.navigationBarDividerColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }

        val decor = window.decorView
        decor.setOnApplyWindowInsetsListener { view, insets ->
            sendInsets(insets)
            view.onApplyWindowInsets(insets)
        }
        decor.rootWindowInsets?.let(::sendInsets)
        decor.requestApplyInsets()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback = OnBackInvokedCallback {
                if (!nativeBack()) {
                    moveTaskToBack(true)
                }
            }.also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, it
                )
            }
        }
    }

    @Keep
    fun isVoxAutoUpdateEnabled(): Boolean = VoxUpdater.isEnabled(this)

    @Keep
    fun setVoxAutoUpdate(value: String) = runOnUiThread { VoxUpdater.setEnabled(this, value == "on") }

    @Keep
    fun openVoxInstallPermission() = runOnUiThread { VoxUpdater.openInstallSettings(this) }

    @Keep
    fun copyVoxVersion(version: String) = runOnUiThread {
        getSystemService(android.content.ClipboardManager::class.java)
            ?.setPrimaryClip(android.content.ClipData.newPlainText("Vox version", version))
    }

    @Keep
    fun showVoxWhatsNew() = runOnUiThread { VoxUpdater.checkNow(this) }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        getSharedPreferences("vox-launch", MODE_PRIVATE).edit().remove("recent-task-version").apply()
        if (fullLaunchPending && window.decorView.hasWindowFocus()) {
            if (launchOverlay == null) showVoxLaunchAnimation(full = true)
        } else if (fullLaunchPending) {
            return
        } else {
            if (returningToApp) {
                returningToApp = false
                showVoxLaunchAnimation(full = false)
            }
            VoxUpdater.resume(this)
        }
    }

    override fun onPause() {
        activityResumed = false
        stopVoxLaunchAudio()
        VoxUpdater.pause(this)
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        VoxPlaybackService.playerVisible = true
        startService(Intent(this, VoxPlaybackService::class.java))
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            val prefs = getSharedPreferences("vox-ui", MODE_PRIVATE)
            if (!prefs.getBoolean("asked_playback_notifications", false)) {
                prefs.edit().putBoolean("asked_playback_notifications", true).apply()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 563)
            }
        }
    }

    @Keep
    fun voxAccountCommand(request: String) = runOnUiThread { voxAccount.command(request) }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveVoxIntent(intent)
    }

    private fun receiveVoxIntent(intent: Intent) {
        if (intent.type == VoxPlaylistFiles.MIME) {
            val attachment = when (intent.action) {
                Intent.ACTION_VIEW -> intent.data
                Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                } else {
                    intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
                }
                else -> null
            } ?: return
            intent.data = null
            intent.removeExtra(Intent.EXTRA_STREAM)
            voxAccount.importPlaylist(attachment)
            return
        }
        val callback = intent.data ?: return
        if (VoxOAuthActivity.matches(callback)) {
            intent.data = null
            voxAccount.finishGoogle(callback)
        }
    }

    fun chooseVoxAvatar() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        try {
            startActivityForResult(intent, VOX_AVATAR_REQUEST)
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "No photo picker is available.", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    @Keep
    fun chooseVoxPlaylistFile() = runOnUiThread {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(VoxPlaylistFiles.MIME, "application/octet-stream", "application/json"))
        }
        try {
            startActivityForResult(intent, VOX_PLAYLIST_REQUEST)
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "No document picker is available.", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    @Keep
    fun chooseVoxAudioFiles() = runOnUiThread {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            startActivityForResult(intent, VOX_AUDIO_REQUEST)
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "No audio picker is available.", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private external fun nativeImportSong(path: String, title: String, durationMs: Long): Boolean

    private fun importAudio(uri: android.net.Uri): Boolean {
        val temp = File.createTempFile("vox-import-", ".m4a", cacheDir)
        try {
            val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                ?.substringBeforeLast('.') ?: "Imported song"
            val source = contentResolver.openInputStream(uri) ?: return false
            source.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val length = input.read(buffer)
                        if (length < 0) break
                        total += length
                        if (total > 32L * 1024 * 1024) return false
                        output.write(buffer, 0, length)
                    }
                }
            }
            val metadata = android.media.MediaMetadataRetriever()
            val duration = try {
                metadata.setDataSource(temp.absolutePath)
                if (metadata.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes") return false
                metadata.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } finally {
                metadata.release()
            }
            return nativeImportSong(temp.absolutePath, name, duration)
        } finally {
            temp.delete()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VOX_AVATAR_REQUEST && resultCode == RESULT_OK) {
            data?.data?.let(voxAccount::uploadAvatar)
        }
        if (requestCode == VOX_AUDIO_REQUEST && resultCode == RESULT_OK) {
            val selected = data?.let { response ->
                response.clipData?.let { items -> List(items.itemCount) { items.getItemAt(it).uri } }
                    ?: listOfNotNull(response.data)
            }.orEmpty()
            exportExecutor.execute {
                val added = selected.count { runCatching { importAudio(it) }.getOrDefault(false) }
                runOnUiThread {
                    val message = if (added == selected.size && added > 0) "$added imported to Downloads"
                        else "$added of ${selected.size} imported. Use M4A audio up to 32 MB per file."
                    android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        if (requestCode == VOX_PLAYLIST_REQUEST && resultCode == RESULT_OK) {
            data?.data?.let(voxAccount::importPlaylist)
        }
    }

    @Keep
    fun exportDownloadedSong(path: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !exportExecutor.isShutdown) {
            exportExecutor.execute { exportAudio(File(path)) }
        }
    }

    private fun exportExistingDownloads() {
        val preferences = getSharedPreferences("vox_downloads", MODE_PRIVATE)
        if (preferences.getBoolean("existing_songs_exported", false)) return

        var success = true
        for (file in File(filesDir, "downloads").walkTopDown()) {
            if (file.isFile && file.extension in setOf("m4a", "webm") && !exportAudio(file)) {
                success = false
            }
        }
        if (success) preferences.edit().putBoolean("existing_songs_exported", true).apply()
    }

    @Keep
    fun deleteVoxExportedSong(path: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || exportExecutor.isShutdown) return
        exportExecutor.execute {
            runCatching {
                val root = File(filesDir, "downloads").canonicalFile.toPath()
                val file = File(path).canonicalFile
                if (!file.toPath().startsWith(root)) return@runCatching
                val parent = file.parentFile ?: return@runCatching
                val album = root.relativize(parent.toPath()).toString()
                val folder = "${Environment.DIRECTORY_MUSIC}/Vox/" + if (album.isEmpty()) "" else "$album/"
                val media = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val selection = "${MediaStore.Audio.Media.DISPLAY_NAME} = ? AND " +
                    "${MediaStore.Audio.Media.RELATIVE_PATH} = ? AND owner_package_name = ?"
                contentResolver.delete(media, selection, arrayOf(file.name, folder, packageName))
            }.onFailure { Log.w("YtmNativeActivity", "Could not remove exported Vox audio", it) }
        }
    }

    private fun exportAudio(file: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val media = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val resolver = contentResolver
        return try {
            val root = File(filesDir, "downloads").canonicalFile.toPath()
            val source = file.canonicalFile
            if (!source.toPath().startsWith(root) || !source.isFile) return false
            val mime = when (source.extension) {
                "m4a" -> "audio/mp4"
                "webm" -> "audio/webm"
                else -> return false
            }
            val album = root.relativize(source.parentFile!!.toPath()).toString()
            val folder = "${Environment.DIRECTORY_MUSIC}/Vox/" +
                if (album.isEmpty()) "" else "$album/"
            val nameColumn = MediaStore.Audio.Media.DISPLAY_NAME
            val pathColumn = MediaStore.Audio.Media.RELATIVE_PATH
            val pendingColumn = MediaStore.Audio.Media.IS_PENDING
            resolver.query(
                media, arrayOf(MediaStore.Audio.Media._ID),
                "$nameColumn = ? AND $pathColumn = ? AND $pendingColumn = 0",
                arrayOf(source.name, folder), null
            )?.use { if (it.moveToFirst()) return true }

            val entry = ContentValues().apply {
                put(nameColumn, source.name)
                put(MediaStore.Audio.Media.MIME_TYPE, mime)
                put(pathColumn, folder)
                put(pendingColumn, 1)
            }
            val uri = resolver.insert(media, entry) ?: throw IOException("No media entry")
            try {
                val output = resolver.openOutputStream(uri, "w") ?: throw IOException("No media stream")
                output.use { dest -> source.inputStream().use { it.copyTo(dest) } }
                if (resolver.update(uri, ContentValues().apply { put(pendingColumn, 0) }, null, null) == 0) {
                    throw IOException("Media entry was not published")
                }
            } catch (error: Exception) {
                resolver.delete(uri, null, null)
                throw error
            }
            true
        } catch (error: Exception) {
            Log.w("YtmNativeActivity", "Could not copy download to Music/Vox", error)
            false
        }
    }

    fun requestRecognitionMic() = runOnUiThread {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            nativeRecognitionPermission(true)
        } else if (!requestingMic) {
            requestingMic = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECOGNITION_MIC_REQUEST)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RECOGNITION_MIC_REQUEST) {
            requestingMic = false
            nativeRecognitionPermission(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
        }
    }

    fun startRecognitionMic(token: String) {
        val id = token.toUIntOrNull()?.toInt() ?: return
        micSession.set(id)
        micExecutor.execute {
            if (micSession.get() == id) recordRecognitionMic(id)
        }
    }

    fun stopRecognitionMic(token: String) {
        val id = token.toUIntOrNull()?.toInt() ?: return
        micSession.compareAndSet(id, 0)
    }

    private fun recordRecognitionMic(id: Int) {
        val rate = 48000
        val channels = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val min = AudioRecord.getMinBufferSize(rate, channels, format)
        if (min <= 0) {
            nativeRecognitionRate(id, 0)
            return
        }
        var recorder: AudioRecord? = null
        try {
            val input = AudioRecord(MediaRecorder.AudioSource.MIC, rate, channels, format, maxOf(min, 9600))
            recorder = input
            check(input.state == AudioRecord.STATE_INITIALIZED)
            if (micSession.get() != id) return
            input.startRecording()
            check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            nativeRecognitionRate(id, input.sampleRate)
            val samples = ShortArray(2400)
            while (micSession.get() == id) {
                val count = input.read(samples, 0, samples.size)
                if (count < 0) break
                if (count > 0 && micSession.get() == id) nativeRecognitionAudio(id, samples, count)
            }
        } catch (error: RuntimeException) {
            Log.w("YtmNativeActivity", "Could not record for song recognition", error)
        } finally {
            recorder?.let {
                if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) runCatching { it.stop() }
                it.release()
            }
            if (micSession.compareAndSet(id, 0)) nativeRecognitionRate(id, 0)
        }
    }

    override fun onStop() {
        returningToApp = true
        val installed = packageManager.getPackageInfo(packageName, 0)
        val version = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
        getSharedPreferences("vox-launch", MODE_PRIVATE).edit().putLong("recent-task-version", version).apply()
        clearVoxLaunchAnimation()
        VoxPlaybackService.playerVisible = false
        val listening = micSession.getAndSet(0)
        if (listening != 0) nativeRecognitionRate(listening, 0)
        super.onStop()
    }

    fun enterImmersive() = runOnUiThread { updateImmersive(true) }

    private var orientationBeforeVideo: Int? = null

    @Keep
    fun enterVideoLandscape() = runOnUiThread {
        if (orientationBeforeVideo == null) orientationBeforeVideo = requestedOrientation
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    fun exitImmersive() = runOnUiThread {
        orientationBeforeVideo?.let { requestedOrientation = it }
        orientationBeforeVideo = null
        updateImmersive(false)
    }

    @Keep
    fun exitVoxFromBack() = runOnUiThread {
        if (!isFinishing) finishAndRemoveTask()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            if (activityResumed && fullLaunchPending && launchOverlay == null) {
                showVoxLaunchAnimation(full = true)
            }
            if (immersive) updateImmersive(true)
            if (::voxAccount.isInitialized) voxAccount.command(jsonObject("action" to "sync-library").toString())
        }
    }

    private fun updateImmersive(enabled: Boolean) {
        immersive = enabled
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (enabled) controller.hide(WindowInsets.Type.systemBars())
                else controller.show(WindowInsets.Type.systemBars())
            }
        } else {
            val mask = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            val flags = window.decorView.systemUiVisibility
            window.decorView.systemUiVisibility = if (enabled) flags or mask else flags and mask.inv()
        }
        val decor = window.decorView
        decor.rootWindowInsets?.let(::sendInsets)
        decor.requestApplyInsets()
    }

    private fun sendInsets(insets: WindowInsets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val types = WindowInsets.Type.displayCutout() or
                (if (immersive) 0 else WindowInsets.Type.systemBars())
            val bars = insets.getInsetsIgnoringVisibility(types)
            nativeSetInsets(bars.left, bars.top, bars.right, bars.bottom)
        } else if (immersive) {
            val cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) insets.displayCutout else null
            nativeSetInsets(
                cutout?.safeInsetLeft ?: 0, cutout?.safeInsetTop ?: 0,
                cutout?.safeInsetRight ?: 0, cutout?.safeInsetBottom ?: 0
            )
        } else {
            nativeSetInsets(
                insets.stableInsetLeft, insets.stableInsetTop,
                insets.stableInsetRight, insets.stableInsetBottom
            )
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
            && event.keyCode == KeyEvent.KEYCODE_BACK
        ) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                onBackPressed()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // Android 12 and older still route the system Back button here.
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (!nativeBack()) {
            moveTaskToBack(true)
        }
    }

    override fun onDestroy() {
        // Home and Back move the task to the background. If Android finishes the
        // root activity first on task removal, exit before native teardown can block.
        if (isFinishing && isTaskRoot && !isChangingConfigurations) {
            VoxPlaybackService.finishPlaybackTask(this)
            return
        }
        clearVoxLaunchAnimation()
        VoxUpdater.destroy(this)
        micSession.set(0)
        micExecutor.shutdownNow()
        exportExecutor.shutdown()
        nativeClearMedia()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        }
        voxAccount.close()
        nativeClearVox()
        nativeDetachGoogle()
        super.onDestroy()
        nativeReset()
    }

    companion object {
        private var coldLaunchComplete = false
        private const val RECOGNITION_MIC_REQUEST = 561
        private const val VOX_AVATAR_REQUEST = 562
        private const val VOX_AUDIO_REQUEST = 565
        private const val VOX_PLAYLIST_REQUEST = 564

        init {
            System.loadLibrary("ytm_rs")
        }
    }
}
