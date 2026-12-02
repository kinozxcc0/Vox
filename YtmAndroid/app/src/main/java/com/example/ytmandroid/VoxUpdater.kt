package com.example.ytmandroid

import android.app.Activity
import android.app.AlertDialog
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
    private var offeredSettings = false
    private var notesDialog: android.app.Dialog? = null
    private var pendingConfirmation: Intent? = null
    private data class Update(val tag: String, val code: Long, val sha256: String)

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
        showWhatsNew(screen, automatic = true)
        pendingConfirmation?.let { showConfirmation(screen, it) }
        ui.removeCallbacks(tick)
        ui.postDelayed(tick, 1800L)
    }

    private fun prefs(context: Context) = context.getSharedPreferences("vox-updater", Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean("auto-update", true)

    fun setEnabled(screen: Activity, enabled: Boolean) {
        prefs(screen).edit().putBoolean("auto-update", enabled).apply()
        if (!enabled) return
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
        runCatching { screen.startActivity(intent) }
    }

    fun showWhatsNew(screen: Activity, automatic: Boolean = false) {
        if (notesDialog?.isShowing == true || screen.isFinishing || screen.isDestroyed) return
        val preferences = prefs(screen)
        val installed = screen.packageManager.getPackageInfo(screen.packageName, 0)
        val code = versionCode(installed)
        val lastSeen = preferences.getLong("seen-version", 0)
        val completed = preferences.getLong("target", 0) == code
        val upgraded = lastSeen in 1L until code ||
            (lastSeen == 0L && installed.lastUpdateTime > installed.firstInstallTime)
        if (automatic && !completed && !upgraded) {
            if (lastSeen == 0L) preferences.edit().putLong("seen-version", code).apply()
            return
        }
        val updatedAutomatically = completed && preferences.getBoolean("automatic", false)
        val version = installed.versionName.orEmpty()
        val changes = runCatching {
            screen.assets.open("vox-whats-new.txt").bufferedReader().useLines { lines ->
                lines.map(String::trim).filter(String::isNotEmpty).take(12).toList()
            }
        }.getOrDefault(emptyList())
        val density = screen.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun surface(fill: Int, radius: Int) = android.graphics.drawable.GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius).toFloat()
        }
        val white = android.graphics.Color.WHITE
        val card = android.widget.LinearLayout(screen).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = surface(0xEF192033.toInt(), 28).apply { setStroke(dp(1), 0x447B9CCD) }
            setPadding(dp(24), dp(22), dp(24), dp(18))
        }
        fun label(copy: String, size: Float, strong: Boolean = false) = android.widget.TextView(screen).apply {
            text = copy
            textSize = size
            setTextColor(if (strong) white else 0xFFE0E6F3.toInt())
            if (strong) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        card.addView(label(if (automatic) "Welcome to Vox $version" else "Vox $version", 23f, true))
        if (updatedAutomatically) card.addView(label("Vox was updated automatically.", 14f).apply {
            setPadding(0, dp(8), 0, 0)
        })
        card.addView(label("What's New", 17f, true).apply { setPadding(0, dp(18), 0, dp(8)) })
        val body = label(changes.joinToString("\n\n") { "• $it" }, 15f)
        card.addView(android.widget.ScrollView(screen).apply {
            addView(body)
        }, android.widget.LinearLayout.LayoutParams(-1, minOf(dp(220),
            maxOf(dp(92), dp(changes.size * 43)))))
        val dialog = android.app.Dialog(screen).apply { setOwnerActivity(screen) }
        val button = android.widget.Button(screen).apply {
            text = "Continue"
            isAllCaps = false
            setTextColor(white)
            background = surface(0xFF36558B.toInt(), 20)
            setOnClickListener {
                preferences.edit().putLong("seen-version", code).remove("target").remove("automatic").apply()
                dialog.dismiss()
            }
        }
        card.addView(button, android.widget.LinearLayout.LayoutParams(dp(132), dp(46)).apply {
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            topMargin = dp(16)
        })
        dialog.setContentView(card)
        dialog.setOnDismissListener { if (notesDialog === dialog) notesDialog = null }
        dialog.setCanceledOnTouchOutside(false)
        notesDialog = dialog
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.5f)
            setLayout(minOf(screen.resources.displayMetrics.widthPixels - dp(32), dp(430)), -2)
        }
    }

    fun pause(screen: Activity) {
        if (activity === screen) activity = null
        ui.removeCallbacks(tick)
    }

    private fun check(screen: Activity) {
        if (!isEnabled(screen) || notesDialog?.isShowing == true) return
        if (busy || committing || pendingConfirmation != null || VoxPlaybackService.updateWouldInterruptPlayback()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCheck < 900_000L) return
        lastCheck = now
        val context = screen.applicationContext
        busy = true
        worker.execute {
            val update = runCatching { readUpdate() }.getOrNull()
            val installed = context.packageManager.getPackageInfo(context.packageName, 0)
            ui.post {
                busy = false
                val current = activity ?: return@post
                if (!isEnabled(current) || update == null || update.code <= versionCode(installed)) return@post
                if (!context.packageManager.canRequestPackageInstalls()) {
                    if (!offeredSettings) {
                        offeredSettings = true
                        AlertDialog.Builder(current)
                            .setTitle("Allow Vox updates")
                            .setMessage("To install future Vox updates from GitHub, allow installs from Vox in Android Settings.")
                            .setNegativeButton("Later", null)
                            .setPositiveButton("Open Settings") { _, _ ->
                                lastCheck = -900_000L
                                openInstallSettings(current)
                            }.show()
                    }
                    return@post
                }
                busy = true
                worker.execute {
                    val apk = runCatching { downloadVerified(context, update) }.getOrNull()
                    ui.post staged@{
                        busy = false
                        if (apk == null) return@staged
                        if (activity == null || !isEnabled(context) || VoxPlaybackService.updateWouldInterruptPlayback()) {
                            apk.delete()
                            lastCheck = -900_000L
                            return@staged
                        }
                        committing = true
                        val installer = context.packageManager.packageInstaller
                        worker.execute {
                            val sid = runCatching { prepareSession(context, installer, apk) }.getOrNull()
                            apk.delete()
                            ui.post {
                                if (sid == null) {
                                    committing = false
                                } else if (activity == null || !isEnabled(context) || VoxPlaybackService.updateWouldInterruptPlayback()) {
                                    runCatching { installer.abandonSession(sid) }
                                    committing = false
                                    lastCheck = -900_000L
                                } else {
                                    runCatching { commitSession(context, installer, sid, update) }.onFailure {
                                        runCatching { installer.abandonSession(sid) }
                                        context.getSharedPreferences("vox-updater", Context.MODE_PRIVATE).edit().remove("target").remove("automatic").apply()
                                        committing = false
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun readUpdate(): Update {
        val metadata = connection("$RELEASES/latest/download/vox-update.json") { stream ->
            val bytes = stream.readNBytesCompat(4097)
            require(bytes.size <= 4096)
            JSONObject(bytes.toString(Charsets.UTF_8).trimStart('\uFEFF'))
        }
        val tag = metadata.getString("tag")
        val hash = metadata.getString("sha256")
        require(tag.matches(Regex("v[0-9]+\\.[0-9]+\\.[0-9]+")) && hash.matches(Regex("[a-fA-F0-9]{64}")))
        return Update(tag, metadata.getLong("versionCode"), hash)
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

    private fun <T> connection(address: String, read: (InputStream) -> T): T {
        val conn = URL(address).openConnection() as javax.net.ssl.HttpsURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        try {
            return conn.inputStream.use(read)
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadVerified(context: Context, update: Update): File {
        val apk = File.createTempFile("vox-update-", ".apk", context.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            connection("$RELEASES/download/${update.tag}/Vox.apk") { stream ->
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
                    }
                }
            }
            require(digest.digest().joinToString("") { "%02x".format(it) }.equals(update.sha256, true))
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val candidate = requireNotNull(pm.getPackageArchiveInfo(apk.path, flags))
            val installed = pm.getPackageInfo(context.packageName, flags)
            require(candidate.packageName == context.packageName && versionCode(candidate) == update.code && update.code > versionCode(installed))
            val expected = signers(installed)
            require(expected.isNotEmpty() && expected == signers(candidate))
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
        if (!isEnabled(screen) || VoxPlaybackService.updateWouldInterruptPlayback()) return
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
            if (status != PackageInstaller.STATUS_SUCCESS) prefs.edit().remove("target").remove("automatic").apply()
        }
        committing = status == PackageInstaller.STATUS_PENDING_USER_ACTION
    }
}

class VoxUpdateResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = VoxUpdater.result(context, intent)
}
