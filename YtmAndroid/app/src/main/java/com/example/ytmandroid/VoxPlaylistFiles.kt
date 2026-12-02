package com.example.ytmandroid

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/** Grants temporary access to a single exported Vox playlist. */
class VoxPlaylistFiles : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = MIME
    private fun file(uri: Uri): File {
        val ctx = requireNotNull(context)
        val name = uri.pathSegments.singleOrNull()?.takeIf { FILE_NAME.matches(it) }
            ?: throw FileNotFoundException("Invalid playlist attachment")
        return File(directory(ctx), name).takeIf { it.isFile }
            ?: throw FileNotFoundException("Playlist attachment expired")
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read only")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val file = file(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map { when (it) {
                OpenableColumns.DISPLAY_NAME -> "Vox playlist.voxplaylist"
                OpenableColumns.SIZE -> file.length()
                else -> null
            } })
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        const val MIME = "application/vnd.voxmusic.playlist+json"
        private const val MAX_BYTES = 4 * 1024 * 1024
        private const val MAX_TRACKS = 500
        private val FILE_NAME = Regex("[0-9a-f-]{36}\\.voxplaylist")
        private val TRACK_ID = Regex("[A-Za-z0-9_-]{1,64}")
        private fun directory(context: Context) = File(context.cacheDir, "shared-playlists")

        internal fun prepareShare(context: Context, playlist: JSONObject): Intent {
            val folder = directory(context)
            folder.mkdirs()
            val now = System.currentTimeMillis()
            folder.listFiles()?.filter { it.isFile && now - it.lastModified() > 86_400_000L }?.forEach { it.delete() }
            val name = "${UUID.randomUUID()}.voxplaylist"
            val data = jsonObject("format" to 1, "title" to playlist.getString("title"), "tracks" to playlist.getJSONArray("tracks"))
            val bytes = data.toString().toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_BYTES)
            File(folder, name).writeBytes(bytes)
            val uri = Uri.Builder().scheme("content").authority(context.packageName + ".voxplaylists").appendPath(name).build()
            return Intent(Intent.ACTION_SEND).setType(MIME).apply {
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(context.contentResolver, "Vox playlist", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        internal fun read(context: Context, uri: Uri): JSONObject {
            require(uri.scheme == "content")
            val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                val result = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val count = stream.read(chunk)
                    if (count < 0) break
                    require(result.size() + count <= MAX_BYTES)
                    result.write(chunk, 0, count)
                }
                result.toByteArray()
            } ?: throw FileNotFoundException("Could not read playlist")
            return decode(bytes)
        }

        internal fun decode(bytes: ByteArray): JSONObject {
            require(bytes.size <= MAX_BYTES)
            val source = JSONObject(String(bytes, Charsets.UTF_8))
            require(source.optInt("format") == 1)
            val title = source.getString("title").trim().take(100)
            require(title.isNotEmpty())
            val incoming = source.getJSONArray("tracks")
            require(incoming.length() in 1..MAX_TRACKS)
            val tracks = JSONArray()
            val seen = mutableSetOf<String>()
            for (i in 0 until incoming.length()) {
                val song = incoming.getJSONObject(i)
                val id = song.getString("id")
                require(TRACK_ID.matches(id))
                if (!seen.add(id)) continue
                val artists = JSONArray()
                val people = song.optJSONArray("artists") ?: JSONArray()
                for (j in 0 until minOf(people.length(), 12)) {
                    people.optJSONObject(j)?.optString("name")?.take(160)?.let { artists.put(jsonObject("name" to it)) }
                }
                val thumbs = JSONArray()
                val art = song.optJSONArray("thumbs") ?: JSONArray()
                for (j in 0 until minOf(art.length(), 8)) {
                    val thumb = art.optJSONObject(j) ?: continue
                    val url = thumb.optString("url")
                    val image = Uri.parse(url)
                    val host = image.host.orEmpty().lowercase(java.util.Locale.ROOT)
                    if (url.length <= 2048 && image.scheme == "https" && image.userInfo == null &&
                        (host == "i.ytimg.com" || host == "lh3.googleusercontent.com" || host == "lh3.google.com")) {
                        thumbs.put(jsonObject("url" to url, "width" to thumb.optInt("width").coerceIn(0, 4096),
                            "height" to thumb.optInt("height").coerceIn(0, 4096)))
                    }
                }
                tracks.put(jsonObject("id" to id, "title" to song.getString("title").take(250), "artists" to artists,
                    "thumbs" to thumbs, "video" to song.optBoolean("video"),
                    "music_video" to song.optBoolean("music_video"), "explicit" to song.optBoolean("explicit")))
            }
            return jsonObject("title" to title, "tracks" to tracks)
        }
    }
}
