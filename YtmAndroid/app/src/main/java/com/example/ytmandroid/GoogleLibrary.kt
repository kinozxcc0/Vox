package com.example.ytmandroid

import android.app.Activity
import android.app.NativeActivity
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.concurrent.Executors

@Suppress("DEPRECATION")
internal class GoogleLibrary(
    private val activity: NativeActivity,
    private val publish: (Int, String) -> Unit,
    private val publishPlaylist: (String, Int, String) -> Unit,
) {
    companion object {
        private const val REQUEST = 7610
        private const val CONNECTED = "connected"
        private const val READ_SCOPE = "https://www.googleapis.com/auth/youtube.readonly"
        private const val API_ROOT = "https://www.googleapis.com/youtube/v3"
    }

    private val prefs = activity.getSharedPreferences("ytm_google_library", Context.MODE_PRIVATE)
    private val client = Identity.getAuthorizationClient(activity)
    private val worker = Executors.newSingleThreadExecutor()
    private var generation = 0
    private var pending = false
    private var destroyed = false
    private var accessToken: String? = null

    fun restore() {
        if (prefs.getBoolean(CONNECTED, false)) connect(interactive = false)
    }

    fun connect(interactive: Boolean = true) {
        if (pending || destroyed) return
        pending = true
        val requestGeneration = ++generation
        publish(1, "")
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(READ_SCOPE)))
            .build()
        client.authorize(request)
            .addOnSuccessListener { result ->
                if (!active(requestGeneration)) return@addOnSuccessListener
                if (!result.hasResolution()) {
                    load(result, requestGeneration)
                    return@addOnSuccessListener
                }
                val resolution = result.pendingIntent
                if (!interactive || resolution == null) {
                    clearState()
                    return@addOnSuccessListener
                }
                try {
                    activity.startIntentSenderForResult(resolution.intentSender, REQUEST, null, 0, 0, 0)
                } catch (_: IntentSender.SendIntentException) {
                    fail("Could not open Google sign-in.")
                }
            }
            .addOnFailureListener { error ->
                if (active(requestGeneration)) {
                    val code = (error as? ApiException)?.statusCode
                    if (!interactive) clearState()
                    else fail(if (code == null) "Google authorization failed." else "Google authorization failed (code $code). Check the app's OAuth registration.")
                }
            }
    }

    fun activityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST) return false
        if (destroyed) return true
        if (resultCode != Activity.RESULT_OK || data == null) {
            clearState()
            return true
        }
        pending = true
        try {
            load(client.getAuthorizationResultFromIntent(data), generation)
        } catch (error: ApiException) {
            fail("Google authorization failed (code ${error.statusCode}).")
        }
        return true
    }

    fun disconnect() {
        val token = accessToken
        clearState()
        if (token != null) {
            client.clearToken(ClearTokenRequest.builder().setToken(token).build())
        }
    }

    fun close() {
        destroyed = true
        ++generation
        accessToken = null
        worker.shutdownNow()
    }

    private fun active(requestGeneration: Int): Boolean =
        !destroyed && generation == requestGeneration

    private fun clearState() {
        ++generation
        pending = false
        accessToken = null
        prefs.edit().remove(CONNECTED).apply()
        publish(0, "")
    }

    private fun fail(message: String) {
        pending = false
        publish(3, message)
    }

    private fun load(result: AuthorizationResult, requestGeneration: Int) {
        val token = result.accessToken
        if (token.isNullOrBlank()) {
            fail("Google did not grant access to the YouTube library.")
            return
        }
        accessToken = token
        publish(1, "")
        worker.execute {
            try {
                val library = JSONObject()
                    .put("likes", readAll("videos", "myRating", "like", token))
                    .put("playlists", readAll("playlists", "mine", "true", token))
                activity.runOnUiThread {
                    if (active(requestGeneration)) {
                        pending = false
                        prefs.edit().putBoolean(CONNECTED, true).apply()
                        publish(2, library.toString())
                    }
                }
            } catch (error: Exception) {
                activity.runOnUiThread {
                    if (active(requestGeneration)) {
                        val code = (error as? HttpError)?.code
                        if (code == 401) accessToken = null
                        fail(if (code == null) "Could not load your YouTube library." else "YouTube library request failed (HTTP $code).")
                    }
                }
            }
        }
    }

    fun playlist(id: String) {
        if (destroyed) return
        val token = accessToken
        if (token == null) {
            publishPlaylist(id, 3, "Refresh your Google library to reconnect.")
            return
        }
        val requestGeneration = generation
        worker.execute {
            try {
                val items = readAll("playlistItems", "playlistId", id, token).toString()
                activity.runOnUiThread {
                    if (active(requestGeneration)) publishPlaylist(id, 2, items)
                }
            } catch (error: Exception) {
                activity.runOnUiThread {
                    if (active(requestGeneration)) {
                        val message = if ((error as? HttpError)?.code == 401) {
                            "Google access expired. Refresh your library and try again."
                        } else {
                            "Could not load this YouTube playlist."
                        }
                        publishPlaylist(id, 3, message)
                    }
                }
            }
        }
    }

    private fun readAll(path: String, filter: String, value: String, token: String): JSONArray {
        val playlistItems = path == "playlistItems"
        val fields = if (playlistItems) {
            "nextPageToken,items(snippet(title,channelTitle,resourceId(videoId)))"
        } else {
            "nextPageToken,items(id,snippet(title,channelTitle))"
        }
        val entries = JSONArray()
        val seenPageTokens = mutableSetOf<String>()
        var pageToken: String? = null
        do {
            val uri = Uri.parse("$API_ROOT/$path").buildUpon()
                .appendQueryParameter("part", "snippet")
                .appendQueryParameter("maxResults", "50")
                .appendQueryParameter(filter, value)
                .appendQueryParameter("fields", fields)
            pageToken?.let { uri.appendQueryParameter("pageToken", it) }
            val page = readPage(uri.build().toString(), token)
            val items = page.optJSONArray("items") ?: JSONArray()
            for (index in 0 until items.length()) {
                val item = items.getJSONObject(index)
                val snippet = item.optJSONObject("snippet") ?: continue
                val id = if (playlistItems) {
                    snippet.optJSONObject("resourceId")?.optString("videoId").orEmpty()
                } else {
                    item.optString("id")
                }
                if (id.isBlank()) continue
                entries.put(JSONObject()
                    .put("id", id)
                    .put("title", snippet.optString("title", id))
                    .put("channel", snippet.optString("channelTitle")))
            }
            pageToken = page.optString("nextPageToken").takeIf { it.isNotBlank() }
            if (pageToken != null && !seenPageTokens.add(pageToken)) {
                throw IOException("YouTube returned a repeated page token")
            }
        } while (pageToken != null)
        return entries
    }

    private fun readPage(url: String, token: String): JSONObject {
        val connection = URL(url).openConnection() as javax.net.ssl.HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 12_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")
            val code = connection.responseCode
            if (code != 200) throw HttpError(code)
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        } finally {
            connection.disconnect()
        }
    }

    private class HttpError(val code: Int) : IOException()
}
