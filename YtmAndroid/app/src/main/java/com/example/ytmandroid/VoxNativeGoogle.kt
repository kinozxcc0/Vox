package com.example.ytmandroid

import android.app.Activity
import android.util.Base64
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialManagerCallback
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executor

internal object VoxNativeGoogle {
    fun signIn(activity: Activity, clientId: String, message: (String) -> Unit, onFailure: () -> Unit, result: (String, String) -> Unit) {
        val random = ByteArray(32).apply(SecureRandom()::nextBytes)
        val nonce = Base64.encodeToString(random, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val digest = MessageDigest.getInstance("SHA-256").digest(nonce.toByteArray(Charsets.UTF_8))
        val hashedNonce = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val option = GetSignInWithGoogleOption.Builder(clientId).setNonce(hashedNonce).build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        android.util.Log.i("VoxGoogleAuth", "picker_requested")
        CredentialManager.create(activity).getCredentialAsync(
            activity, request, null, Executor { activity.runOnUiThread(it) },
            object : CredentialManagerCallback<GetCredentialResponse, GetCredentialException> {
                override fun onResult(response: GetCredentialResponse) {
                    android.util.Log.i("VoxGoogleAuth", "picker_result activityClosing=${activity.isDestroyed || activity.isFinishing}")
                    if (activity.isDestroyed || activity.isFinishing) return
                    val credential = response.credential
                    val token = if (credential is CustomCredential &&
                        credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                    ) runCatching { GoogleIdTokenCredential.createFrom(credential.data).idToken }.getOrNull()
                    else null
                    android.util.Log.i("VoxGoogleAuth", if (token.isNullOrBlank()) "token_missing" else "token_ready")
                    if (token.isNullOrBlank()) {
                        onFailure()
                        message("Vox could not read the Google sign-in result.")
                    } else result(token, nonce)
                }

                override fun onError(e: GetCredentialException) {
                    android.util.Log.w("VoxGoogleAuth", "picker_error ${e.javaClass.simpleName}")
                    onFailure()
                    if (!activity.isDestroyed && !activity.isFinishing && e !is GetCredentialCancellationException) {
                        message("Google sign-in could not start. Check Google Play services and the Vox OAuth configuration.")
                    }
                }
            }
        )
    }
}
