package com.example.ytmandroid

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun jsonObject(vararg values: Pair<String, Any>): JSONObject =
    JSONObject().apply { values.forEach { (key, value) -> put(key, value) } }

internal class VoxAccountApi {
    companion object {
        private const val PROJECT = "https://gaudkpfcmmiydoemgguw.supabase.co"
        private const val KEY = "sb_publishable_ZIIUsQWvDgxPPJG8UkYInQ_gseTsspI"
    }

    class Failure(val status: Int, val code: String) : IOException()

    fun auth(path: String, body: JSONObject, method: String = "POST", token: String? = null): JSONObject =
        json(request("/auth/v1/$path", method, body?.toString()?.toByteArray(Charsets.UTF_8), token))

    fun googleEnabled(): Boolean = json(request("/auth/v1/settings", "GET", null, null))
        .optJSONObject("external")?.optBoolean("google") == true

    fun googleUrl(challenge: String): Uri = Uri.parse("$PROJECT/auth/v1/authorize").buildUpon()
        .appendQueryParameter("provider", "google")
        .appendQueryParameter("redirect_to", VoxOAuthActivity.CALLBACK)
        .appendQueryParameter("code_challenge", challenge)
        .appendQueryParameter("code_challenge_method", "s256")
        .appendQueryParameter("prompt", "select_account")
        .build()

    fun deleteAccount(token: String) {
        request("/functions/v1/delete-vox-account", "POST", null, token)
    }

    fun profile(token: String): JSONObject = json(request("/auth/v1/user", "GET", null, token))

    fun uploadAvatar(id: String, jpeg: ByteArray, token: String) {
        request("/storage/v1/object/vox-avatars/$id/avatar.jpg", "POST", jpeg, token, "image/jpeg")
    }

    fun avatarUrl(id: String, token: String): String {
        val reply = json(request(
            "/storage/v1/object/sign/vox-avatars/$id/avatar.jpg", "POST",
            jsonObject("expiresIn" to 3600).toString().toByteArray(Charsets.UTF_8), token
        ))
        val path = reply.getString("signedURL")
        require(path.startsWith("/object/sign/vox-avatars/"))
        return "$PROJECT/storage/v1$path"
    }

    private fun json(text: String) = if (text.isBlank()) JSONObject() else JSONObject(text)

    fun data(path: String, token: String, method: String = "GET", body: JSONObject? = null): JSONArray {
        val result = request("/rest/v1/$path", method, body?.toString()?.toByteArray(Charsets.UTF_8), token)
        return if (result.isBlank() || result == "null") JSONArray() else JSONArray(result)
    }

    private fun request(
        path: String, method: String, body: ByteArray?, token: String?,
        contentType: String = "application/json; charset=utf-8"
    ): String {
        val connection = URI.create(PROJECT + path).toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = method
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("apikey", KEY)
            connection.setRequestProperty("Accept", "application/json")
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", contentType)
                if (contentType == "image/jpeg") connection.setRequestProperty("x-upsert", "true")
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                val code = runCatching { JSONObject(text).let { it.optString("error_code", it.optString("code", it.optString("error"))) } }.getOrDefault("")
                throw Failure(status, code)
            }
            return text
        } finally {
            connection.disconnect()
        }
    }
}

// Keep the refresh token encrypted at rest and out of Android auto-backup.
internal class VoxSessionStore(context: Context, name: String = "vox-account-session") {
    private val file = java.io.File(context.noBackupFilesDir, name)
    private val atomic = android.util.AtomicFile(file)
    private val alias = "vox-session-v1"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    fun read(): JSONObject? {
        if (!file.exists()) return null
        return runCatching {
            val payload = JSONObject(String(atomic.readFully(), Charsets.UTF_8))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(payload.getString("iv"), Base64.NO_WRAP)))
            JSONObject(String(cipher.doFinal(Base64.decode(payload.getString("data"), Base64.NO_WRAP)), Charsets.UTF_8))
        }.getOrElse { clear(); null }
    }

    fun write(value: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val payload = jsonObject(
            "iv" to Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
            "data" to Base64.encodeToString(cipher.doFinal(value.toString().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        )
        val output = atomic.startWrite()
        try {
            output.write(payload.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (error: Exception) {
            atomic.failWrite(output)
            throw error
        }
    }

    fun clear() = atomic.delete()
}
