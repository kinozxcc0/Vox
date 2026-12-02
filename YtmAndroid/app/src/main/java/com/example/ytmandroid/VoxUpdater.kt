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
        val prefs = screen.getSharedPreferences("vox-updater", Context.MODE_PRIVATE)
        val installed = screen.packageManager.getPackageInfo(screen.packageName, 0)
        val installedCode = versionCode(installed)
        val lastSeen = prefs.getLong("seen-version", 0)
        val completedUpdate = prefs.getLong("target", 0) == installedCode
        if (completedUpdate || (lastSeen > 0 && lastSeen < installedCode)) {
            val changes = runCatching {
                screen.assets.open("vox-whats-new.txt").bufferedReader().useLines { lines ->
                    lines.map { it.trim() }.filter { it.isNotEmpty() }.take(12).toList()
                }
            }.getOrDefault(emptyList())
            val version = installed.versionName.orEmpty()
            val summary = if (completedUpdate && prefs.getBoolean("automatic", false))
                "Vox was automatically updated to version $version.\n\n"
                else ""
            val body = changes.joinToString("\n") { "• $it" }
            prefs.edit().putLong("seen-version", installedCode).remove("target").remove("automatic").apply()
            AlertDialog.Builder(screen)
                .setTitle("Welcome to Vox $version")
                .setMessage(summary + "What's New\n\n" + body)
                .setPositiveButton("Continue", null)
                .show()
        } else if (lastSeen == 0L) {
            prefs.edit().putLong("seen-version", installedCode).apply()
        }
        pendingConfirmation?.let { showConfirmation(screen, it) }
        ui.removeCallbacks(tick)
        ui.postDelayed(tick, 1800L)
    }

    fun pause(screen: Activity) {
        if (activity === screen) activity = null
        ui.removeCallbacks(tick)
    }

    private fun check(screen: Activity) {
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
                if (update == null || update.code <= versionCode(installed)) return@post
                if (!context.packageManager.canRequestPackageInstalls()) {
                    if (!offeredSettings) {
                        offeredSettings = true
                        AlertDialog.Builder(current)
                            .setTitle("Allow Vox updates")
                            .setMessage("To install future Vox updates from GitHub, allow installs from Vox in Android Settings.")
                            .setNegativeButton("Later", null)
                            .setPositiveButton("Open Settings") { _, _ ->
                                lastCheck = -900_000L
                                current.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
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
                        if (activity == null || VoxPlaybackService.updateWouldInterruptPlayback()) {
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
                                } else if (activity == null || VoxPlaybackService.updateWouldInterruptPlayback()) {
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
        if (VoxPlaybackService.updateWouldInterruptPlayback()) return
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
