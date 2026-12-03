package com.example.ytmandroid

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/** Release checks run off the UI thread while Vox is open. */
@Suppress("DEPRECATION")
internal object VoxUpdater {
    private const val RELEASES = "https://github.com/kinozxcc0/Vox/releases"
    private const val MAX_APK_BYTES = 160L * 1024 * 1024
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var activity: Activity? = null
    private var lastCheck = -900_000L
    private var busy = false
    private var committing = false
    private var queuedUpdate: Update? = null
    private var skippedCode = 0L
    private var notesDialog: android.app.Dialog? = null
    private var pendingConfirmation: Intent? = null
    private data class Update(val tag: String, val code: Long, val sha256: String, val notes: List<String>)

    private val tick = object : Runnable {
        override fun run() {
            val screen = activity ?: return
            pendingConfirmation?.let { showConfirmation(screen, it) }
            check(screen)
            ui.postDelayed(this, 30_000L)
        }
    }

    fun resume(screen: Activity) {
        activity = screen
        if (screen.packageManager.canRequestPackageInstalls()) {
            queuedUpdate?.let { update ->
                queuedUpdate = null
                install(screen, update)
            }
        }
        pendingConfirmation?.let { showConfirmation(screen, it) }
        ui.removeCallbacks(tick)
        ui.post(tick)
    }

    private fun prefs(context: Context) = context.getSharedPreferences("vox-updater", Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean("auto-update", true)

    fun setEnabled(screen: Activity, enabled: Boolean) {
        prefs(screen).edit().putBoolean("auto-update", enabled).apply()
        if (!enabled) { queuedUpdate = null; return }
        lastCheck = -900_000L
        if (!screen.packageManager.canRequestPackageInstalls()) {
            openInstallSettings(screen)
        } else {
            ui.removeCallbacks(tick)
            ui.post(tick)
        }
    }

    fun destroy(screen: Activity) {
        notesDialog?.takeIf { it.context === screen || it.ownerActivity === screen }?.dismiss()
    }

    fun openInstallSettings(screen: Activity) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${screen.packageName}"))
        runCatching { screen.startActivity(intent) }.onFailure {
            queuedUpdate = null
            message(screen, "Open Install unknown apps in Android Settings and allow Vox.")
        }
    }

    private fun showWhatsNew(screen: Activity, update: Update) {
        if (notesDialog?.isShowing == true || screen.isFinishing || screen.isDestroyed) return
        val version = update.tag.removePrefix("v")
        val changes = update.notes
        val density = screen.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun surface(fill: Int, radius: Int) = android.graphics.drawable.GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius).toFloat()
        }
        val white = android.graphics.Color.WHITE
        val card = android.widget.LinearLayout(screen).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = surface(0xED242424.toInt(), 26).apply { setStroke(dp(1), 0x40FFFFFF) }
            setPadding(dp(16), dp(16), dp(16), dp(18))
        }
        fun label(copy: String, size: Float, strong: Boolean = false) = android.widget.TextView(screen).apply {
            text = copy
            textSize = size
            setTextColor(if (strong) white else 0xFFEAEAEA.toInt())
            if (strong) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        // Title and long release notes scroll together. The actions are a separate, fixed footer.
        val scroll = android.widget.ScrollView(screen).apply {
            addView(android.widget.LinearLayout(screen).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(label("Vox $version is now available", 22f, true))
                addView(label(changes.joinToString("\n\n") { "• $it" }, 15f).apply {
                    setPadding(0, dp(12), 0, dp(8))
                })
            })
        }
        card.addView(scroll, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
        val dialog = android.app.Dialog(screen).apply { setOwnerActivity(screen) }
        val actions = android.widget.LinearLayout(screen).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(10), 0, dp(3))
        }
        fun action(title: String, color: Int, run: () -> Unit) {
            actions.addView(label(title, 15f, true).apply {
                gravity = android.view.Gravity.CENTER
                minHeight = dp(52)
                setPadding(dp(6), dp(8), dp(6), dp(8))
                includeFontPadding = true
                isFocusable = true
                accessibilityDelegate = object : android.view.View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: android.view.View, info: android.view.accessibility.AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = "android.widget.Button"
                    }
                }
                background = surface(color, 14)
                setOnClickListener { dialog.dismiss(); run() }
            }, android.widget.LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), dp(4)) })
        }
        action("Skip for now", 0xFF414141.toInt()) { skippedCode = update.code }
        action("Update", 0xFF505050.toInt()) { requestInstall(screen, update) }
        card.addView(actions)
        dialog.setContentView(card)
        dialog.setOnCancelListener { skippedCode = update.code }
        dialog.setOnDismissListener { if (notesDialog === dialog) notesDialog = null }
        dialog.setCanceledOnTouchOutside(false)
        notesDialog = dialog
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.36f)
            val metrics = screen.resources.displayMetrics
            val visible = android.graphics.Rect()
            screen.window.decorView.getWindowVisibleDisplayFrame(visible)
            val width = visible.width().takeIf { it > 0 } ?: metrics.widthPixels
            val height = visible.height().takeIf { it > 0 } ?: metrics.heightPixels
            setLayout((width - dp(24)).coerceIn(1, dp(430)),
                (height - dp(40)).coerceIn(1, dp(560)))
        }
    }

    fun pause(screen: Activity) {
        if (activity === screen) activity = null
        ui.removeCallbacks(tick)
    }

    fun checkNow(screen: Activity) {
        skippedCode = 0
        queuedUpdate = null
        lastCheck = -900_000L
        check(screen, manual = true)
    }

    private fun check(screen: Activity, manual: Boolean = false) {
        if ((!manual && !isEnabled(screen)) || notesDialog?.isShowing == true ||
            busy || committing || (queuedUpdate != null && !manual) || pendingConfirmation != null) return
        val now = SystemClock.elapsedRealtime()
        if (!manual && now - lastCheck < 30_000L) return
        lastCheck = now
        busy = true
        worker.execute {
            val found = runCatching { readUpdate() }
            ui.post {
                busy = false
                if (found.isFailure) lastCheck = SystemClock.elapsedRealtime()
                val current = activity ?: return@post
                if (!manual && !isEnabled(current)) return@post
                val update = found.getOrNull()
                val installed = current.packageManager.getPackageInfo(current.packageName, 0)
                if (update != null && update.code > versionCode(installed) && update.code != skippedCode) {
                    showWhatsNew(current, update)
                } else if (manual) {
                    message(current, if (found.isSuccess) "Vox is up to date." else "Could not check for an update. Try again.")
                }
            }
        }
    }

    private fun requestInstall(screen: Activity, update: Update) {
        if (!screen.packageManager.canRequestPackageInstalls()) {
            queuedUpdate = update
            openInstallSettings(screen)
            return
        }
        install(screen, update)
    }

    private fun message(context: Context, copy: String) =
        android.widget.Toast.makeText(context, copy, android.widget.Toast.LENGTH_LONG).show()

    private fun progress(context: Context, percent: Int?, done: Boolean = false) {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val channel = "vox-update-download"
        if (done) { manager.cancel(9912); return }
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(android.app.NotificationChannel(channel, "Vox updates", android.app.NotificationManager.IMPORTANCE_LOW))
        val notification = android.app.Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading Vox update")
            .setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(100, percent ?: 0, percent == null).build()
        runCatching { manager.notify(9912, notification) }
    }

    private class UpdateVerificationException(message: String) : Exception(message)

    private fun install(screen: Activity, update: Update) {
        if (busy || committing) return
        busy = true
        val context = screen.applicationContext
        progress(context, null)
        worker.execute {
            val installer = context.packageManager.packageInstaller
            val ready = runCatching {
                val apk = try {
                    downloadVerified(context, update)
                } catch (_: java.io.IOException) {
                    downloadVerified(context, update)
                }
                try { prepareSession(context, installer, apk) } finally { apk.delete() }
            }
            ui.post {
                busy = false
                progress(context, null, done = true)
                val session = ready.getOrNull()
                if (session == null) {
                    val failure = ready.exceptionOrNull()
                    android.util.Log.w("VoxUpdater", "Failed to prepare ${update.tag}", failure)
                    val detail = when (failure) {
                        is UpdateVerificationException -> failure.message.orEmpty()
                        is java.io.IOException -> "Vox could not download the update. Try again when online."
                        else -> "Vox could not prepare the update for Android to install."
                    }
                    message(context, detail)
                } else {
                    committing = true
                    runCatching { commitSession(context, installer, session, update) }.onFailure {
                        committing = false
                        runCatching { installer.abandonSession(session) }
                        message(context, "Android could not start the Vox update.")
                    }
                }
            }
        }
    }

    private fun readUpdate(): Update {
        val metadata = connection("$RELEASES/latest/download/vox-update.json", fresh = true) { stream ->
            val bytes = stream.readNBytesCompat(16385)
            require(bytes.size <= 16384)
            JSONObject(bytes.toString(Charsets.UTF_8).trimStart('\uFEFF'))
        }
        val tag = metadata.getString("tag")
        val hash = metadata.getString("sha256")
        require(tag.matches(Regex("v[0-9]+\\.[0-9]+\\.[0-9]+")) && hash.matches(Regex("[a-fA-F0-9]{64}")))
        val notes = metadata.optJSONArray("notes")
        val releaseNotes = (0 until minOf(notes?.length() ?: 0, 12)).mapNotNull { index ->
            // Older release manifests serialized PowerShell file metadata alongside the line.
            val raw = notes?.opt(index)
            val line = when (raw) {
                is JSONObject -> raw.opt("value") as? String
                is String -> if (raw.trimStart().startsWith("{")) {
                    runCatching { JSONObject(raw).opt("value") as? String }.getOrNull()
                } else raw
                else -> null
            }
            line?.trim()?.take(400)?.takeIf { it.isNotBlank() }
        }
        return Update(tag, metadata.getLong("versionCode"), hash, releaseNotes)
    }

    private fun InputStream.readNBytesCompat(limit: Int): ByteArray {
        val bytes = ByteArray(limit)
        var length = 0
        while (length < limit) {
            val amount = read(bytes, length, limit - length)
            if (amount < 0) break
            length += amount
        }
        return bytes.copyOf(length)
    }

    private fun <T> connection(address: String, fresh: Boolean = false, onLength: (Long) -> Unit = {}, read: (InputStream) -> T): T {
        val conn = URL(address).openConnection() as javax.net.ssl.HttpsURLConnection
        if (fresh) {
            conn.useCaches = false
            conn.setRequestProperty("Cache-Control", "no-cache")
        }
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        try {
            return conn.inputStream.use { stream -> onLength(conn.contentLengthLong); read(stream) }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadVerified(context: Context, update: Update): File {
        val apk = File.createTempFile("vox-update-", ".apk", context.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var downloadLength = -1L
            var reported = 0L
            fun download(name: String) {
                connection("$RELEASES/download/${update.tag}/$name", fresh = true, onLength = { totalBytes ->
                    downloadLength = totalBytes
                }) { stream ->
                    apk.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val length = stream.read(buffer)
                            if (length < 0) break
                            total += length
                            require(total <= MAX_APK_BYTES)
                            digest.update(buffer, 0, length)
                            output.write(buffer, 0, length)
                            if (downloadLength > 0 && total - reported >= 256 * 1024) {
                                reported = total
                                progress(context, (100 * total / downloadLength).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                }
            }
            try {
                download("Vox-${update.tag.removePrefix("v")}.apk")
            } catch (_: java.io.FileNotFoundException) {
                digest.reset()
                reported = 0L
                download("Vox.apk")
            }
            if (!digest.digest().joinToString("") { "%02x".format(it) }.equals(update.sha256, true)) {
                throw UpdateVerificationException("The downloaded APK does not match the Vox release checksum.")
            }
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val candidate = pm.getPackageArchiveInfo(apk.path, flags)
                ?: throw UpdateVerificationException("Android could not read the downloaded Vox APK.")
            val installed = pm.getPackageInfo(context.packageName, flags)
            if (candidate.packageName != context.packageName || versionCode(candidate) != update.code ||
                update.code <= versionCode(installed)
            ) {
                throw UpdateVerificationException("The downloaded APK has an unexpected Vox package or version.")
            }
            val expected = signers(installed)
            if (expected.isEmpty() || expected != signers(candidate)) {
                throw UpdateVerificationException("The update signature differs from the installed Vox app.")
            }
            return apk
        } catch (failure: Exception) {
            apk.delete()
            throw failure
        }
    }

    private fun signers(info: PackageInfo): Set<android.content.pm.Signature> =
        (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures).orEmpty().toSet()

    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    private fun prepareSession(context: Context, installer: PackageInstaller, apk: File): Int {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        params.setSize(apk.length())
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
            }
            return id
        } catch (failure: Exception) {
            runCatching { installer.abandonSession(id) }
            throw failure
        }
    }

    private fun commitSession(context: Context, installer: PackageInstaller, id: Int, update: Update) {
        val result = Intent(context, VoxUpdateResult::class.java)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val sender = PendingIntent.getBroadcast(context, id, result, flags).intentSender
        val prefs = context.getSharedPreferences("vox-updater", Context.MODE_PRIVATE)
        kotlin.check(prefs.edit().putLong("target", update.code).putBoolean("automatic", Build.VERSION.SDK_INT >= 31).commit())
        installer.openSession(id).use { it.commit(sender) }
    }

    private fun showConfirmation(screen: Activity, intent: Intent) {
        if (runCatching { screen.startActivity(intent) }.isSuccess) pendingConfirmation = null
    }

    fun result(context: Context, result: Intent) {
        val status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val prefs = context.getSharedPreferences("vox-updater", Context.MODE_PRIVATE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            prefs.edit().putBoolean("automatic", false).commit()
            pendingConfirmation = if (Build.VERSION.SDK_INT >= 33) result.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else result.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            activity?.let { screen -> pendingConfirmation?.let { showConfirmation(screen, it) } }
        } else {
            pendingConfirmation = null
            if (status != PackageInstaller.STATUS_SUCCESS) {
                prefs.edit().remove("target").remove("automatic").apply()
                message(context, "The Vox update was not installed.")
            }
        }
        committing = status == PackageInstaller.STATUS_PENDING_USER_ACTION
    }
}

class VoxUpdateResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = VoxUpdater.result(context, intent)
}
