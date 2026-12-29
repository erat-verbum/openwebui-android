package com.openwebui.android.web

import android.Manifest
import android.content.pm.PackageManager
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebViewMediaPermissionsManifestTest {
    @Test
    fun manifestDeclaresPermissionsRequiredForWebViewMediaCapture() {
        val app = RuntimeEnvironment.getApplication()
        val info = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_PERMISSIONS,
        )
        val requested = info.requestedPermissions?.toSet().orEmpty()
        assertTrue(
            "RECORD_AUDIO is required for WebView microphone capture",
            Manifest.permission.RECORD_AUDIO in requested,
        )
        assertTrue(
            "Chromium WebView also requires MODIFY_AUDIO_SETTINGS to select a recording device",
            Manifest.permission.MODIFY_AUDIO_SETTINGS in requested,
        )
        assertTrue(
            "CAMERA is required for WebView camera capture",
            Manifest.permission.CAMERA in requested,
        )
    }
}
