package com.openwebui.android.web

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File

/**
 * Hosts [ChatWebViewController.webView] and wires file-picker, camera capture, and
 * microphone/camera permission requests to Activity Result launchers. Back navigation is left to
 * the host Activity (`controller.handleBack()`); the controller lifecycle is owned by the caller.
 */
@Composable
fun ChatWebView(controller: ChatWebViewController, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var pendingFileMultiple by remember { mutableStateOf(false) }
    var pendingCaptureFile by remember { mutableStateOf<File?>(null) }
    var pendingCaptureUri by remember { mutableStateOf<Uri?>(null) }

    fun finishFileCallback(values: Array<Uri>?) {
        val callback = pendingFileCallback
        pendingFileCallback = null
        pendingFileMultiple = false
        if (callback != null) {
            try {
                callback.onReceiveValue(values)
            } catch (_: Throwable) {
            }
        }
    }

    fun clearPendingCapture() {
        pendingCaptureUri = null
        val file = pendingCaptureFile
        pendingCaptureFile = null
        if (file != null) {
            try {
                file.delete()
            } catch (_: Throwable) {
            }
        }
    }

    val fileChooserLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (pendingFileCallback == null) return@rememberLauncherForActivityResult
        val uris = if (result.resultCode == Activity.RESULT_OK) {
            selectedUris(result.data)
        } else {
            null
        }
        val values = when {
            uris == null -> null
            pendingFileMultiple -> uris.toTypedArray()
            else -> arrayOf(uris.first())
        }
        finishFileCallback(values)
    }

    val captureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { success ->
        val uri = pendingCaptureUri
        val file = pendingCaptureFile
        pendingCaptureUri = null
        pendingCaptureFile = null
        if (success && uri != null) {
            finishFileCallback(arrayOf(uri))
        } else {
            if (file != null) {
                try {
                    file.delete()
                } catch (_: Throwable) {
                }
            }
            finishFileCallback(null)
        }
    }

    val capturePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val uri = pendingCaptureUri
        if (granted && uri != null) {
            try {
                captureLauncher.launch(uri)
            } catch (_: Throwable) {
                clearPendingCapture()
                finishFileCallback(null)
            }
        } else {
            clearPendingCapture()
            finishFileCallback(null)
        }
    }

    fun startCapture(): Boolean {
        val directory = File(context.cacheDir, "captures")
        if (!directory.exists() && !directory.mkdirs()) return false
        val file = File(directory, "capture-${System.currentTimeMillis()}.jpg")
        val uri = try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (_: Throwable) {
            return false
        }
        pendingCaptureFile = file
        pendingCaptureUri = uri
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return try {
                captureLauncher.launch(uri)
                true
            } catch (_: Throwable) {
                clearPendingCapture()
                false
            }
        }
        return try {
            capturePermissionLauncher.launch(Manifest.permission.CAMERA)
            true
        } catch (_: Throwable) {
            clearPendingCapture()
            false
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        val request = controller.pendingPermissionRequest
        controller.pendingPermissionRequest = null
        if (request != null) {
            try {
                val supported = supportedResources(request)
                val allGranted = supported.isNotEmpty() &&
                    androidPermissionsFor(supported).all { permission ->
                        ContextCompat.checkSelfPermission(context, permission) ==
                            PackageManager.PERMISSION_GRANTED
                    }
                if (allGranted) request.grant(supported) else request.deny()
            } catch (_: Throwable) {
                try {
                    request.deny()
                } catch (_: Throwable) {
                }
            }
        }
    }

    DisposableEffect(controller) {
        controller.onFileChooserRequested = { params, callback ->
            val previous = pendingFileCallback
            pendingFileCallback = null
            if (previous != null) {
                try {
                    previous.onReceiveValue(null)
                } catch (_: Throwable) {
                }
            }
            clearPendingCapture()
            pendingFileCallback = callback
            pendingFileMultiple =
                params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
            if (params.isCaptureEnabled && acceptsImageCapture(params)) {
                if (!startCapture()) {
                    finishFileCallback(null)
                }
            } else {
                try {
                    fileChooserLauncher.launch(buildFileChooserIntent(params))
                } catch (_: Throwable) {
                    finishFileCallback(null)
                }
            }
        }

        controller.onPermissionRequested = permission@{ request ->
            try {
                if (controller.pendingPermissionRequest != null) {
                    request.deny()
                    return@permission
                }
                val supported = supportedResources(request)
                if (supported.isEmpty()) {
                    request.deny()
                    return@permission
                }
                val missing = androidPermissionsFor(supported).filter { permission ->
                    ContextCompat.checkSelfPermission(context, permission) !=
                        PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) {
                    request.grant(supported)
                } else {
                    controller.pendingPermissionRequest = request
                    try {
                        permissionLauncher.launch(missing.toTypedArray())
                    } catch (_: Throwable) {
                        controller.pendingPermissionRequest = null
                        request.deny()
                    }
                }
            } catch (_: Throwable) {
                if (controller.pendingPermissionRequest === request) {
                    controller.pendingPermissionRequest = null
                }
                try {
                    request.deny()
                } catch (_: Throwable) {
                }
            }
        }

        onDispose {
            controller.onFileChooserRequested = null
            controller.onPermissionRequested = null
            finishFileCallback(null)
            clearPendingCapture()
            controller.pendingPermissionRequest?.let { request ->
                controller.pendingPermissionRequest = null
                try {
                    request.deny()
                } catch (_: Throwable) {
                }
            }
        }
    }

    // Wrap the WebView in a plain FrameLayout: hosting a WebView directly in Compose's
    // AndroidView makes some WebView versions compute CSS viewport units (vh/dvh) as 0,
    // which collapses Open WebUI's h-dvh layout to a blank screen. Key on the controller so
    // replacing it (for example fallback web-only mode) never leaves the old WebView attached.
    key(controller) {
        AndroidView(
            factory = { context ->
                val container = FrameLayout(context)
                val web = controller.webView
                (web.parent as? ViewGroup)?.removeView(web)
                container.addView(
                    web,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
                container
            },
            modifier = modifier,
        )
    }
}

private fun acceptsImageCapture(params: WebChromeClient.FileChooserParams): Boolean =
    params.acceptTypes.orEmpty().any { raw ->
        val type = raw.trim().lowercase()
        type == "image/*" || type.startsWith("image/")
    }

private fun buildFileChooserIntent(params: WebChromeClient.FileChooserParams): Intent {
    val intent = params.createIntent()
    if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
    }
    val resolved = resolveChooserMimeTypes(params.acceptTypes.orEmpty().toList())
    intent.type = resolved.type
    if (resolved.extras.isNotEmpty()) {
        intent.putExtra(Intent.EXTRA_MIME_TYPES, resolved.extras.toTypedArray())
    } else {
        intent.removeExtra(Intent.EXTRA_MIME_TYPES)
    }
    return intent
}

private fun selectedUris(data: Intent?): List<Uri>? {
    if (data == null) return null
    val uris = mutableListOf<Uri>()
    val clip = data.clipData
    if (clip != null) {
        for (index in 0 until clip.itemCount) {
            val uri = clip.getItemAt(index).uri
            if (uri != null) uris += uri
        }
    } else {
        val uri = data.data
        if (uri != null) uris += uri
    }
    return uris.takeIf { it.isNotEmpty() }
}

private fun supportedResources(request: PermissionRequest): Array<String> =
    request.resources.orEmpty()
        .filter {
            it == PermissionRequest.RESOURCE_AUDIO_CAPTURE ||
                it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
        }
        .distinct()
        .toTypedArray()

private fun androidPermissionsFor(resources: Array<String>): Array<String> = buildList {
    if (resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
        add(Manifest.permission.RECORD_AUDIO)
    }
    if (resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
        add(Manifest.permission.CAMERA)
    }
}.distinct().toTypedArray()
