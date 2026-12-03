package com.example.ytmandroid

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

internal class VoxAccount(
    private val activity: YtmNativeActivity,
    private val publish: (String) -> Unit,
) {
    private data class Session(val access: String, val refresh: String, val email: String, val expires: Long) {
        fun json() = jsonObject("access" to access, "refresh" to refresh, "email" to email, "expires" to expires)
    }

    private val api = VoxAccountApi()
    private val store = VoxSessionStore(activity)
    private val googleAttempt = VoxSessionStore(activity, "vox-google-pkce")
    @Volatile private var palette = DialogPalette()
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var closed = false
    private var session: Session? = null
    private var playlists = JSONArray()
    private val savedItems = mutableMapOf<String, LinkedHashMap<String, JSONObject>>()
    private val itemId = Regex("[A-Za-z0-9_-]{1,128}")
    private var libraryNotice = ""
    private var lastSync = 0L
    private var selection: JSONObject? = null
    private var displayName = ""
    private var avatar = ""

    fun command(command: String) {
        if (closed) return
        try {
            worker.execute {
                if (closed) return@execute
                try {
                    val request = JSONObject(command)
                    request.optJSONObject("palette")?.let {
                        palette = DialogPalette(it.getLong("panel").toInt(), it.getLong("text").toInt(), it.getLong("accent").toInt())
                    }
                    val action = request.getString("action")
                    if (action == "account") {
                        showAccount(session?.email)
                        return@execute
                    }
                    when (action) {
                        "restore" -> {
                            session = store.read()?.let {
                                Session(it.getString("access"), it.getString("refresh"), it.getString("email"), it.getLong("expires"))
                            }
                            if (session != null) {
                                state()
                                refreshAccount()
                            }
                        }
                        "confirm-signout" -> if (session != null) confirmSignOut()
                        "signout" -> {
                            googleAttempt.clear()
                            val old = session
                            clearAccount()
                            state()
                            if (old != null) runCatching {
                                api.auth("logout?scope=local", JSONObject(), token = old.access)
                            }
                        }
                        "sync-library" -> if (session != null && android.os.SystemClock.elapsedRealtime() >= lastSync) {
                            lastSync = android.os.SystemClock.elapsedRealtime() + 15_000
                            try {
                                refreshLibrary()
                            } finally {
                                refreshSavedItems()
                            }
                        }
                        "save-items" -> {
                            try {
                                saveItems(request)
                            } catch (error: Exception) {
                                state(libraryError = savedItemsMessage(error))
                                return@execute
                            }
                        }
                        "edit-profile" -> if (session == null) throw LoginRequired() else editProfile()
                        "close" -> selection = null
                        "open" -> loadPlaylist(id(request))
                        "rename", "delete", "play", "share", "download" -> {
                            val playlist = fetchPlaylist(id(request)) ?: throw IOException("Playlist unavailable")
                            when (action) {
                                "rename" -> onUi { renamePlaylist(playlist) }
                                "delete" -> onUi { confirmDeletePlaylist(playlist) }
                                "play", "download" -> {
                                    state(playback = jsonObject(
                                        "tracks" to playlist.getJSONArray("tracks"),
                                        "shuffle" to request.optBoolean("shuffle"),
                                        "download_id" to if (action == "download") id(playlist) else "",
                                        "title" to playlist.getString("title")
                                    ))
                                    return@execute
                                }
                                "share" -> {
                                    sharePlaylist(playlist)
                                    return@execute
                                }
                            }
                        }
                        "new" -> if (session == null) throw LoginRequired() else showCreate(request.optJSONArray("tracks") ?: JSONArray())
                        "pick" -> {
                            val tracks = request.getJSONArray("tracks")
                            if (session == null) {
                                onUi { showAccount(null) }
                            } else {
                                try {
                                    refreshLibrary()
                                } catch (error: IOException) {
                                    if (session == null) throw error
                                }
                                showPicker(JSONArray(playlists.toString()), tracks)
                            }
                        }
                        "append" -> {
                            val playlist = id(request)
                            useSession { token ->
                                api.data("rpc/vox_add_tracks", token, "POST",
                                    jsonObject("playlist" to playlist, "incoming" to request.getJSONArray("tracks")))
                            }
                            fetchPlaylist(playlist)?.let {
                                selection = it
                                updatePlaylistSummary(it)
                            }
                            state("Added to playlist.")
                            return@execute
                        }
                        "remove-track" -> {
                            val playlist = id(request)
                            useSession { token ->
                                api.data("rpc/vox_remove_track", token, "POST",
                                    jsonObject("playlist" to playlist, "video" to request.getString("video")))
                            }
                            fetchPlaylist(playlist)?.let(::updatePlaylistSummary)
                        }
                    }
                    state()
                } catch (error: Exception) {
                    state(message(error))
                }
            }
        } catch (_: RejectedExecutionException) {
            // The activity was destroyed just as a UI action arrived.
        }
    }

    fun restore() = command(jsonObject("action" to "restore").toString())

    fun close() {
        closed = true
        worker.shutdownNow()
    }

    private fun id(obj: JSONObject, name: String = "id"): String = UUID.fromString(obj.getString(name)).toString()

    private fun sessionFrom(result: JSONObject, fallbackEmail: String): Session =
        Session(
            result.getString("access_token"), result.getString("refresh_token"),
            result.optJSONObject("user")?.optString("email")?.takeIf { it.isNotBlank() } ?: fallbackEmail,
            System.currentTimeMillis() / 1000 + result.optLong("expires_in", 3600)
        )

    private fun save(value: Session) {
        // Persist the new refresh token before using it for data requests.
        store.write(value.json())
        val switched = !session?.email.equals(value.email, ignoreCase = true)
        if (switched) clearLibrary()
        session = value
        if (switched) state()
    }

    private fun clearAccount() {
        session = null
        clearLibrary()
        store.clear()
    }

    private fun clearLibrary() {
        selection = null
        playlists = JSONArray()
        savedItems.clear()
        libraryNotice = ""
        lastSync = 0L
        displayName = ""
        avatar = ""
    }

    private fun getSession(force: Boolean = false): Session {
        val current = session ?: throw LoginRequired()
        if (!force && current.expires > System.currentTimeMillis() / 1000 + 60) return current
        val refreshed = try {
            api.auth("token?grant_type=refresh_token", jsonObject("refresh_token" to current.refresh))
        } catch (error: VoxAccountApi.Failure) {
            if (error.status in listOf(400, 401, 403) && error.code != "over_request_rate_limit") {
                clearAccount()
                throw LoginRequired()
            }
            throw error
        }
        return sessionFrom(refreshed, current.email).also(::save)
    }

    private fun <T> useSession(request: (String) -> T): T {
        return try {
            request(getSession().access)
        } catch (error: VoxAccountApi.Failure) {
            if (error.status != 401) throw error
            request(getSession(force = true).access)
        }
    }

    private fun fetchPlaylist(playlist: String): JSONObject? = useSession { token ->
        api.data("vox_playlists?select=id,title,tracks&id=eq.$playlist", token).optJSONObject(0)
    }

    private fun loadPlaylist(playlist: String) {
        selection = fetchPlaylist(playlist) ?: throw IOException("Playlist unavailable")
    }

    private fun renamePlaylist(playlist: JSONObject) {
        val key = id(playlist)
        form("Rename playlist", "Save name", listOf(Field(
            "Playlist name", InputType.TYPE_CLASS_TEXT, playlist.getString("title")
        ))) { fields ->
            val title = fields[0].text.toString().trim()
            if (title.isEmpty() || title.length > 100) {
                fields[0].error = "Use 1–100 characters"
                return@form false
            }
            runRequest(onError = ::notifyUser) {
                useSession { token ->
                    api.data("rpc/vox_rename_playlist", token, "POST", jsonObject("playlist" to key, "new_title" to title))
                }
                fetchPlaylist(key)?.let(::updatePlaylistSummary)
                state("Playlist renamed.")
            }
            true
        }
    }

    private fun confirmDeletePlaylist(playlist: JSONObject) {
        val view = panel()
        val key = id(playlist)
        view.header("Delete playlist?", playlist.getString("title"), centered = true)
        view.action("Delete playlist", danger = true) {
            view.dialog.dismiss()
            runRequest(onError = ::notifyUser) {
                useSession { token -> api.data("vox_playlists?id=eq.$key", token, "DELETE") }
                val remaining = JSONArray()
                for (index in 0 until playlists.length()) {
                    val item = playlists.getJSONObject(index)
                    if (id(item) != key) remaining.put(item)
                }
                playlists = remaining
                if (selection?.let { id(it) } == key) selection = null
                state("Playlist deleted.")
            }
        }
        view.link("Cancel") { view.dialog.dismiss() }
        view.show()
    }

    private fun sharePlaylist(playlist: JSONObject) {
        val tracks = playlist.getJSONArray("tracks")
        if (tracks.length() == 0) {
            state(libraryError = "Add a song before sharing this playlist.")
            return
        }
        val intent = VoxPlaylistFiles.prepareShare(activity, playlist)
        onUi { activity.startActivity(Intent.createChooser(intent, "Share Vox playlist")) }
    }

    fun importPlaylist(uri: Uri) = runRequest(onError = { message ->
        notifyUser(if (message == "Please sign in to Vox.") "Sign in to Vox, then open the playlist file again." else "Could not import this Vox playlist.")
    }) {
        if (session == null) throw LoginRequired()
        val playlist = VoxPlaylistFiles.read(activity, uri)
        state()
        onUi {
            val view = panel()
            view.header("Import Vox playlist?", playlist.getString("title"))
            view.action("Import playlist", primary = true) {
                view.dialog.dismiss()
                runRequest(onError = ::notifyUser) {
                    val key = UUID.randomUUID().toString()
                    playlist.put("id", key)
                    useSession { api.data("vox_playlists", it, "POST", playlist) }
                    updatePlaylistSummary(playlist)
                    state("Playlist imported.")
                    onUi { notifyUser("Playlist added to your Library.") }
                }
            }
            view.link("Cancel") { view.dialog.dismiss() }
            view.show()
        }
    }

    private fun updatePlaylistSummary(playlist: JSONObject) {
        val playlistId = id(playlist)
        val summary = jsonObject(
            "id" to playlistId,
            "title" to playlist.getString("title"),
            "covers" to coverTracks(playlist.getJSONArray("tracks"))
        )
        for (index in 0 until playlists.length()) {
            if (id(playlists.getJSONObject(index)) == playlistId) {
                playlists.put(index, summary)
                if (selection?.let { id(it) } == playlistId) selection = playlist
                return
            }
        }
        val updated = JSONArray().put(summary)
        for (index in 0 until playlists.length()) updated.put(playlists.getJSONObject(index))
        playlists = updated
    }

    private fun coverTracks(tracks: JSONArray): JSONArray = JSONArray().apply {
        for (i in 0 until minOf(4, tracks.length())) tracks.optJSONObject(i)?.let { put(it) }
    }

    private fun refreshLibrary() {
        val result = JSONArray()
        var offset = 0
        while (true) {
            val batch = useSession { token ->
                api.data("vox_playlists?select=id,title,cover0:tracks-%3E0,cover1:tracks-%3E1,cover2:tracks-%3E2,cover3:tracks-%3E3&order=created_at.desc,id.asc&limit=100&offset=$offset", token)
            }
            for (index in 0 until batch.length()) {
                val row = batch.getJSONObject(index)
                val covers = JSONArray()
                for (cover in 0..3) row.optJSONObject("cover$cover")?.let { covers.put(it) }
                result.put(jsonObject("id" to id(row), "title" to row.getString("title"), "covers" to covers))
            }
            if (batch.length() < 100) break
            offset += batch.length()
        }
        playlists = result
        selection?.let { loadPlaylist(id(it)) }
    }

    private fun refreshSavedItems() {
        try {
            val result = mutableMapOf<String, LinkedHashMap<String, JSONObject>>()
            var offset = 0
            while (true) {
                val batch = useSession { token ->
                    api.data("vox_library_items?select=kind,item_id,payload&order=created_at.desc,kind.asc,item_id.asc&limit=100&offset=$offset", token)
                }
                for (index in 0 until batch.length()) {
                    val row = batch.getJSONObject(index)
                    val items = result.getOrPut(row.getString("kind")) { linkedMapOf() }
                    items[row.getString("item_id")] = row.getJSONObject("payload")
                }
                if (batch.length() < 100) break
                offset += batch.length()
            }
            savedItems.clear()
            savedItems.putAll(result)
            libraryNotice = ""
        } catch (error: Exception) {
            libraryNotice = if (session == null) "" else savedItemsMessage(error)
        }
    }

    private fun saveItems(request: JSONObject) {
        val kind = request.getString("kind")
        val entries = request.getJSONArray("items")
        val save = request.getBoolean("save")
        val changes = linkedMapOf<String, JSONObject?>()
        for (index in 0 until entries.length()) {
            val item = entries.getJSONObject(index)
            val key = item.getString("id")
            require(itemId.matches(key))
            changes[key] = if (save) item.getJSONObject("payload") else null
        }
        if (changes.isEmpty()) return
        useSession { token ->
            api.data("rpc/vox_set_library_items", token, "POST",
                jsonObject("item_kind" to kind, "items" to entries, "save" to save))
        }
        val current = savedItems.getOrPut(kind) { linkedMapOf() }
        if (save) {
            val updated = linkedMapOf<String, JSONObject>()
            changes.forEach { (key, payload) -> if (key !in current && payload != null) updated[key] = payload }
            updated.putAll(current)
            savedItems[kind] = updated
        } else {
            changes.keys.forEach { current.remove(it) }
        }
        libraryNotice = ""
    }

    private fun savedItemsMessage(error: Exception): String =
        if (error is VoxAccountApi.Failure && (error.status == 404 || error.code in listOf("42P01", "42501", "PGRST202", "PGRST205"))) {
            "Library setup required. Run VoxSupabase/vox-library.sql in Supabase SQL Editor, then reopen Vox."
        } else if (error is LoginRequired) {
            "Sign in to Vox from the profile sidebar."
        } else {
            message(error)
        }

    private fun refreshAccount() {
        val user = useSession(api::profile)
        val metadata = user.optJSONObject("user_metadata")
        val identities = user.optJSONArray("identities")
        val google = identities?.let { records ->
            (0 until records.length()).asSequence().mapNotNull(records::optJSONObject)
                .firstOrNull { it.optString("provider") == "google" }?.optJSONObject("identity_data")
        }
        displayName = metadata?.optString("vox_display_name").orEmpty().ifBlank {
            google?.optString("full_name").orEmpty().ifBlank { google?.optString("name").orEmpty() }
        }
        val googleAvatar = sequenceOf(google?.optString("avatar_url"), google?.optString("picture"),
            metadata?.optString("avatar_url"), metadata?.optString("picture"))
            .filterNotNull()
            .map(String::trim)
            .firstOrNull { photo ->
                val image = Uri.parse(photo)
                val host = image.host.orEmpty()
                image.scheme == "https" && (host == "googleusercontent.com" || host.endsWith(".googleusercontent.com"))
            }.orEmpty()
        avatar = if (metadata?.optBoolean("vox_avatar") == true) {
            val accountId = id(user)
            try {
                useSession { api.avatarUrl(accountId, it) }.ifBlank { googleAvatar }
            } catch (error: VoxAccountApi.Failure) {
                if (error.status != 404) throw error
                googleAvatar
            }
        } else {
            googleAvatar
        }
        // Publish the profile even if the network is slow while the library loads.
        state()
        try {
            refreshLibrary()
        } finally {
            refreshSavedItems()
        }
    }

    private fun state(
        notice: String = "", busy: Boolean = false, libraryError: String = "", playback: JSONObject? = null
    ) {
        if (!closed) publish(jsonObject(
            "email" to (session?.email ?: ""),
            "display_name" to displayName,
            "avatar" to avatar,
            "busy" to busy,
            "notice" to notice,
            "playlists" to playlists,
            "liked_tracks" to JSONArray(savedItems["song"]?.values.orEmpty()),
            "saved_cards" to JSONObject().apply {
                for ((kind, items) in savedItems) {
                    if (kind != "song") put(kind, JSONArray(items.values))
                }
            },
            "library_notice" to libraryNotice,
            "library_error" to libraryError,
            "playback" to (playback ?: JSONObject.NULL),
            "selection" to (selection ?: JSONObject.NULL)
        ).toString())
    }

    private class LoginRequired : Exception()

    private fun message(error: Exception): String = when (error) {
        is LoginRequired -> "Please sign in to Vox."
        is AccountDeletionUnavailable -> "Vox Music has not deployed Delete Account yet. Contact the app owner."
        is VoxAccountApi.Failure -> when {
            error.code == "avatar_delete_failed" -> "Vox could not remove your profile photo. Try deleting your account again."
            error.code == "account_delete_failed" -> "Vox could not delete your account. Check the delete-vox-account function logs."
            error.code == "invalid_credentials" -> "Check your email and password."
            error.code == "email_not_confirmed" -> "Verify your email before signing in."
            error.code == "otp_expired" || error.code == "invalid_otp" -> "This code is incorrect or expired. Check your email or request another code."
            error.code == "over_email_send_rate_limit" || error.status == 429 -> "Too many requests. Wait before trying again."
            error.code == "email_address_not_authorized" -> "Email delivery is restricted for this project. Use a project team email or configure SMTP."
            error.code == "weak_password" || error.code == "same_password" -> "Choose a different, stronger password."
            error.code == "23514" -> "A playlist can contain up to 500 songs and its name must be 1–100 characters."
            error.status == 404 || error.code == "42501" -> "Playlist access is unavailable. Check the Vox database setup and try again."
            else -> "Vox could not complete this request (HTTP ${error.status})."
        }
        is IOException -> "Could not connect to Vox. Check your internet connection and try again."
        else -> "Vox could not complete this request. Try again."
    }

    private fun runRequest(onError: ((String) -> Unit)? = null, task: () -> Unit) {
        try {
            worker.execute {
                if (closed) return@execute
                state(busy = true)
                try {
                    task()
                } catch (error: Exception) {
                    val reason = message(error)
                    state(reason)
                    if (onError != null) onUi { onError(reason) }
                }
            }
        } catch (_: RejectedExecutionException) {
            // The phone closed the activity before the request could start.
        }
    }

    private fun onUi(block: () -> Unit) {
        activity.runOnUiThread {
            if (!closed && !activity.isFinishing && !activity.isDestroyed) block()
        }
    }

    private data class DialogPalette(
        val background: Int = 0xff19171c.toInt(),
        val text: Int = 0xfff5f3f7.toInt(),
        val accent: Int = 0xffe45a72.toInt()
    )

    private fun panel(): VoxAccountDialog = palette.let {
        VoxAccountDialog(activity, it.background, it.text, it.accent)
    }

    private fun VoxAccountDialog.option(label: String, primary: Boolean = false, next: () -> Unit) =
        action(label, primary) { dialog.dismiss(); next() }

    private fun showAccount(email: String?) = onUi {
        val view = panel()
        if (email == null) {
            view.header("Sign in to Vox", brand = true, centered = true)
            view.option("Continue with Google", true) { startGoogle() }
        } else {
            view.header("Manage Vox account", email, centered = true)
            val preview = view.profilePhoto()
            loadProfilePhoto(preview, avatar)
            view.option("Edit profile") { command(jsonObject("action" to "edit-profile").toString()) }
            view.space(10)
            view.action("Delete account", danger = true) { view.dialog.dismiss(); confirmDeleteAccount() }
            view.link("Close") { view.dialog.dismiss() }
        }
        view.show()
    }

    private fun notifyUser(text: String) {
        android.widget.Toast.makeText(activity, text.replace("YouTube Music", "Server", ignoreCase = true), android.widget.Toast.LENGTH_LONG).show()
    }

    private fun loadProfilePhoto(view: android.widget.ImageView, photo: String) {
        if (photo.isBlank()) return
        try {
            worker.execute {
                val bitmap = runCatching {
                    val connection = java.net.URI.create(photo).toURL().openConnection() as java.net.HttpURLConnection
                    try {
                        connection.instanceFollowRedirects = false
                        connection.connectTimeout = 5000
                        connection.readTimeout = 5000
                        connection.inputStream.use { BitmapFactory.decodeStream(it) }
                    } finally {
                        connection.disconnect()
                    }
                }.getOrNull()
                if (bitmap != null) onUi {
                    view.clearColorFilter()
                    view.setImageBitmap(bitmap)
                }
            }
        } catch (_: RejectedExecutionException) {
            // The activity was closed before the preview started loading.
        }
    }

    private fun confirmSignOut() = onUi {
        val view = panel()
        view.header("Sign out of Vox?", "You can sign back in to access your saved library.", centered = true)
        view.action("Sign out", danger = true) {
            view.dialog.dismiss()
            command(jsonObject("action" to "signout").toString())
        }
        view.link("Cancel") { view.dialog.dismiss() }
        view.show()
    }

    private fun confirmDeleteAccount() {
        val view = panel()
        view.header(
            "Delete Vox account?",
            "This permanently deletes your Vox profile, photo, playlists, and saved songs.",
            brand = true, centered = true
        )
        view.action("Delete account permanently", danger = true) {
            view.dialog.dismiss()
            runRequest(onError = { reason ->
                val error = panel()
                error.header("Couldn’t delete account", reason, centered = true)
                error.action("OK", primary = true) { error.dialog.dismiss() }
                error.show()
            }) {
                try {
                    useSession(api::deleteAccount)
                } catch (error: VoxAccountApi.Failure) {
                    if (error.status == 404 || error.code == "NOT_FOUND") throw AccountDeletionUnavailable()
                    throw error
                }
                googleAttempt.clear()
                clearAccount()
                state("Vox account deleted.")
                onUi {
                    val done = panel()
                    done.header("Vox account deleted", brand = true, centered = true)
                    done.action("OK", primary = true) { done.dialog.dismiss() }
                    done.show()
                }
            }
        }
        view.link("Cancel") { view.dialog.dismiss() }
        view.show()
    }

    private class AccountDeletionUnavailable : Exception()

    private var googleSignInPending = false

    private fun startGoogle() = onUi {
        if (googleSignInPending) return@onUi
        val clientId = getNativeGoogleClientId()
        if (clientId.isBlank()) {
            notifyUser("Vox Google sign-in is not configured in this build.")
        } else {
            googleSignInPending = true
            VoxNativeGoogle.signIn(activity, clientId, ::notifyUser, { googleSignInPending = false }) { idToken, nonce ->
                val loading = panel()
                loading.header("Signing in to Vox", brand = true, centered = true)
                loading.body.addView(android.widget.ProgressBar(activity), android.widget.LinearLayout.LayoutParams(
                    loading.dp(36), loading.dp(36)
                ).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL })
                loading.dialog.setCancelable(false)
                loading.show()
                val finish = {
                    loading.dialog.dismiss()
                    googleSignInPending = false
                }
                runRequest(onError = { reason -> finish(); notifyUser(reason) }) {
                    android.util.Log.i("VoxGoogleAuth", "supabase_exchange_started")
                    val response = try {
                        api.auth("token?grant_type=id_token", jsonObject(
                            "provider" to "google", "id_token" to idToken, "nonce" to nonce
                        ))
                    } catch (error: VoxAccountApi.Failure) {
                        val code = error.code.takeIf { it.matches(Regex("[a-zA-Z0-9_]{1,64}")) } ?: "unknown"
                        android.util.Log.w("VoxGoogleAuth", "supabase_exchange_failed HTTP ${error.status} code=$code")
                        throw error
                    } catch (error: Exception) {
                        android.util.Log.w("VoxGoogleAuth", "supabase_exchange_failed ${error.javaClass.simpleName}")
                        throw error
                    }
                    android.util.Log.i("VoxGoogleAuth", "supabase_exchange_succeeded")
                    save(sessionFrom(response, ""))
                    android.util.Log.i("VoxGoogleAuth", "session_saved")
                    googleAttempt.clear()
                    state("Signed in with Google.")
                    onUi { finish() }
                    refreshAccount()
                    state("Signed in with Google.")
                }
            }
        }
    }

    private fun getNativeGoogleClientId(): String {
        return activity.getString(R.string.vox_google_web_client_id)
    }

    fun finishGoogle(callback: Uri) = runRequest {
        val attempt = googleAttempt.read()
        if (attempt == null || System.currentTimeMillis() - attempt.optLong("started") !in 0..600_000L) {
            googleAttempt.clear()
            state("Google sign-in expired. Tap Continue with Google to try again.")
            return@runRequest
        }
        val code = callback.getQueryParameter("code")
        if (code.isNullOrBlank() || code.length > 512) {
            state("Google sign-in was canceled or could not finish. Try again from Vox.")
            return@runRequest
        }
        val response = api.auth("token?grant_type=pkce", jsonObject(
            "auth_code" to code, "code_verifier" to attempt.getString("verifier")
        ))
        save(sessionFrom(response, ""))
        savedItems.clear()
        libraryNotice = ""
        googleAttempt.clear()
        state("Signed in with Google.")
        refreshAccount()
        state("Signed in with Google.")
    }

    private data class Field(val label: String, val type: Int, val value: String = "")

    private fun form(
        title: String, button: String, fields: List<Field>,
        submit: (List<EditText>) -> Boolean,
    ) {
        val view = panel()
        view.header(title)
        val inputs = fields.map { field ->
            view.fieldLabel(field.label)
            EditText(activity).apply {
                setSingleLine(true)
                inputType = field.type
                hint = field.label
                setText(field.value)
                setTextColor(view.textColor())
                setHintTextColor(view.hintColor())
                textSize = 15f
                background = view.fieldBackground()
                setPadding(view.dp(12), view.dp(7), view.dp(12), view.dp(7))
                minimumHeight = view.dp(48)
                view.body.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                view.space(13)
            }
        }
        view.action(button, true) { if (submit(inputs)) view.dialog.dismiss() }
        view.link("Cancel") { view.dialog.dismiss() }
        view.show()
    }

    private fun editProfile() {
        val name = displayName
        val photo = avatar
        onUi {
            val view = panel()
            view.header("Edit profile", centered = true)
            loadProfilePhoto(view.profilePhoto(), photo)
            view.option("Change display name", true) { changeName(name) }
            view.option("Choose profile photo") { activity.chooseVoxAvatar() }
            view.link("Close") { view.dialog.dismiss() }
            view.show()
        }
    }

    private fun changeName(previous: String) {
        form("Display name", "Save", listOf(Field("Display name", InputType.TYPE_CLASS_TEXT, previous))) { fields ->
            val name = fields[0].text.toString().trim()
            if (name.isEmpty() || name.length > 60) {
                fields[0].error = "Use 1–60 characters"
                return@form false
            }
            runRequest {
                useSession { api.auth("user", jsonObject("data" to jsonObject("vox_display_name" to name)), "PUT", it) }
                displayName = name
                state("Display name saved.")
            }
            true
        }
    }

    fun uploadAvatar(uri: Uri) = runRequest(onError = ::notifyUser) {
        val data = avatarJpeg(uri)
        state()
        if (data == null) {
            onUi { notifyUser("Choose a readable JPG, PNG, or another supported image.") }
            return@runRequest
        }
        onUi {
            val view = panel()
            view.header("Preview profile photo", centered = true)
            view.profilePhoto().apply {
                clearColorFilter()
                setImageBitmap(BitmapFactory.decodeByteArray(data, 0, data.size))
            }
            view.option("Save photo", true) { saveAvatar(data) }
            view.link("Cancel") { view.dialog.dismiss() }
            view.show()
        }
    }

    private fun saveAvatar(data: ByteArray) = runRequest(onError = ::notifyUser) {
        val user = useSession(api::profile)
        val userId = id(user)
        useSession { api.uploadAvatar(userId, data, it) }
        useSession { api.auth("user", jsonObject("data" to jsonObject("vox_avatar" to true)), "PUT", it) }
        avatar = useSession { api.avatarUrl(userId, it) }
        state("Profile photo saved.")
        onUi { notifyUser("Profile photo saved.") }
    }

    private fun avatarJpeg(uri: Uri): ByteArray? {
        val content = activity.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        content.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val shortSide = minOf(bounds.outWidth, bounds.outHeight)
        val longSide = maxOf(bounds.outWidth, bounds.outHeight)
        if (shortSide <= 0 || longSide <= 0) return null

        var sample = 1
        while (longSide / sample > 1024) sample *= 2
        val source = content.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val side = minOf(source.width, source.height)
        val square = Bitmap.createBitmap(source, (source.width - side) / 2, (source.height - side) / 2, side, side)
        val avatar = Bitmap.createScaledBitmap(square, minOf(256, side), minOf(256, side), true)
        return try {
            ByteArrayOutputStream().use { bytes ->
                if (avatar.compress(Bitmap.CompressFormat.JPEG, 85, bytes)) bytes.toByteArray() else null
            }
        } finally {
            if (avatar !== square) avatar.recycle()
            if (square !== source) square.recycle()
            source.recycle()
        }
    }

    private fun showCreate(tracks: JSONArray) = onUi {
        form("New playlist", "Create", listOf(Field("Playlist name", InputType.TYPE_CLASS_TEXT))) { fields ->
            val title = fields[0].text.toString().trim()
            if (title.isEmpty() || title.length > 100) {
                fields[0].error = "Use 1–100 characters"
                return@form false
            }
            val playlist = UUID.randomUUID().toString()
            runRequest {
                useSession { token ->
                    api.data("vox_playlists", token, "POST", jsonObject("id" to playlist, "title" to title, "tracks" to tracks))
                }
                updatePlaylistSummary(jsonObject("id" to playlist, "title" to title, "tracks" to tracks))
                state("Playlist created.")
            }
            true
        }
    }

    private fun showPicker(available: JSONArray, tracks: JSONArray) = onUi {
        val view = panel()
        view.header("Add to playlist", if (available.length() == 0) "Create a playlist to save these songs." else null)
        view.option("New playlist", true) { showCreate(tracks) }
        for (index in 0 until available.length()) {
            val item = available.getJSONObject(index)
            view.option(item.getString("title")) {
                val playlist = id(item)
                runRequest(onError = ::notifyUser) {
                    useSession { token ->
                        api.data("rpc/vox_add_tracks", token, "POST", jsonObject("playlist" to playlist, "incoming" to tracks))
                    }
                    fetchPlaylist(playlist)?.let(::updatePlaylistSummary)
                    state("Added to playlist.")
                    onUi { notifyUser("Added to playlist.") }
                }
            }
        }
        view.link("Cancel") { view.dialog.dismiss() }
        view.show()
    }
}
