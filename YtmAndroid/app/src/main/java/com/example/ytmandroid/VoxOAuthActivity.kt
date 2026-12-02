package com.example.ytmandroid

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle

class VoxOAuthActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val callback = intent.data
        if (intent.action == Intent.ACTION_VIEW && callback != null && matches(callback)) {
            startActivity(Intent(this, YtmNativeActivity::class.java).apply {
                data = callback
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }
        finish()
    }

    companion object {
        const val CALLBACK = "com.example.ytmandroid://vox-auth/google"

        fun matches(uri: Uri): Boolean =
            uri.scheme == "com.example.ytmandroid" && uri.encodedAuthority == "vox-auth" && uri.path == "/google"
    }
}
