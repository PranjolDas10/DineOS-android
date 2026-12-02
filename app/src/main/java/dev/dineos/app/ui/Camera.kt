package dev.dineos.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ZoomState
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.dineos.app.R
import dev.dineos.app.ui.theme.LocalTokens
import java.io.File

/** The phone camera as every screen that takes a photo uses it (Scan, waste, photo proof):
 * permission asked on arrival, CameraX bound to the screen's lifecycle, capture into a cache
 * file that the caller then keeps or drops. */
@Stable
class CameraState internal constructor(
    private val context: Context,
    val controller: LifecycleCameraController,
    val hasCamera: Boolean,
    private val grantedState: MutableState<Boolean>,
    private val askedState: MutableState<Boolean>,
    private val ask: () -> Unit,
) {
    val granted get() = grantedState.value
    val live get() = hasCamera && granted
    var busy by mutableStateOf(false)
        private set

    /** The camera is open and on this screen. CameraX binds on its own thread after the permission
     * is granted, so for a moment [live] is true and a capture would throw "Camera not
     * initialized". The shutter waits for this. */
    var bound by mutableStateOf(false)
        internal set

    /** Takes a photo into the cache. [onSaved] owns the file afterwards. The shutter stays off
     * until the capture is on disk, or, with [holdUntilDone], until the caller says the photo is
     * safely queued ([done]): a second tap in that gap is what made duplicate receipts. */
    fun take(holdUntilDone: Boolean = false, onSaved: (File) -> Unit, onError: () -> Unit) {
        if (busy || !bound) return
        busy = true
        val file = File(context.cacheDir, "capture-${System.nanoTime()}.jpg")
        try {
            capture(file, holdUntilDone, onSaved, onError)
        } catch (_: IllegalStateException) {
            // Unbound between the check and the call (the screen was left): same as a failed capture.
            busy = false
            file.delete()
            onError()
        }
    }

    private fun capture(file: File, holdUntilDone: Boolean, onSaved: (File) -> Unit, onError: () -> Unit) {
        controller.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    if (!holdUntilDone) busy = false
                    onSaved(file)
                }

                override fun onError(exception: ImageCaptureException) {
                    busy = false
                    file.delete()
                    onError()
                }
            },
        )
    }

    /** The photo handed to [take] is queued: the shutter works again. */
    fun done() {
        busy = false
    }

    /** The "Allow camera" button: ask again while Android still lets us, else open Settings,
     * the only place a permission denied for good can be turned back on. */
    fun allow() {
        val activity = context.findActivity()
        if (!askedState.value || activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == true) ask()
        else context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
    }
}

@Composable
fun rememberCamera(): CameraState {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val granted = remember { mutableStateOf(cameraAllowed(context)) }
    val asked = rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted.value = it
        asked.value = true
    }
    // CameraX's controller: preview, tap-to-focus and capture in one object.
    val camera = remember {
        CameraState(
            context,
            LifecycleCameraController(context).apply { setEnabledUseCases(CameraController.IMAGE_CAPTURE) },
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY),
            granted,
            asked,
        ) { permission.launch(Manifest.permission.CAMERA) }
    }
    // Asked on arrival: opening a camera screen is asking for the camera. Re-read on resume, for
    // the owner coming back from turning it on in Settings.
    LaunchedEffect(Unit) { if (camera.hasCamera && !granted.value && !asked.value) permission.launch(Manifest.permission.CAMERA) }
    LifecycleResumeEffect(Unit) {
        granted.value = cameraAllowed(context)
        onPauseOrDispose {}
    }
    // Bound to this screen's lifecycle, so the camera is released as soon as the screen is left.
    val live = camera.live
    DisposableEffect(owner, live) {
        // The zoom state only has a value once CameraX has attached the camera: that is "ready".
        val attached = Observer<ZoomState?> { camera.bound = it != null }
        if (live) {
            camera.controller.bindToLifecycle(owner)
            camera.controller.zoomState.observe(owner, attached)
        }
        onDispose {
            camera.controller.zoomState.removeObserver(attached)
            camera.bound = false
            camera.controller.unbind()
        }
    }
    return camera
}

/** The viewfinder, or why there isn't one (no camera; permission off, with the way back on). */
@Composable
fun CameraFinder(camera: CameraState, modifier: Modifier = Modifier, invoices: Boolean = true, overlay: @Composable BoxScope.() -> Unit = {}) {
    Box(modifier.clip(RoundedCornerShape(16.dp)).background(LocalTokens.current.surfaceSunken)) {
        when {
            !camera.hasCamera -> CameraOff(stringResource(if (invoices) R.string.scan_no_camera else R.string.capture_no_camera), action = null)
            camera.granted -> Viewfinder(camera.controller)
            else -> CameraOff(stringResource(if (invoices) R.string.scan_camera_off_body else R.string.capture_camera_off_body), action = camera::allow)
        }
        overlay()
    }
}

/** 80dp, ringed: the biggest target on the screen, where the thumb rests. */
@Composable
fun Shutter(camera: CameraState, onClick: () -> Unit, invoices: Boolean = true) {
    val label = stringResource(if (invoices) R.string.scan_shutter else R.string.capture_shutter)
    val enabled = camera.live && camera.bound && !camera.busy
    Box(
        Modifier
            .size(80.dp)
            .border(4.dp, MaterialTheme.colorScheme.outline, CircleShape)
            .padding(8.dp)
            .clip(CircleShape)
            .background(if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (camera.busy) CircularProgressIndicator(Modifier.size(28.dp), color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 3.dp)
        else Icon(ImageVector.vectorResource(R.drawable.lucide_camera), contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary)
    }
}

private fun cameraAllowed(context: Context) =
    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun Viewfinder(controller: LifecycleCameraController) {
    AndroidView(
        factory = {
            PreviewView(it).apply {
                this.controller = controller
                scaleType = PreviewView.ScaleType.FILL_CENTER
                // TextureView-backed, so the rounded clip around it applies.
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun CameraOff(body: String, action: (() -> Unit)?) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Icon(ImageVector.vectorResource(R.drawable.lucide_camera), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(32.dp))
        if (action != null) {
            Text(stringResource(R.string.scan_camera_off_title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
        }
        Text(body, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 360.dp))
        if (action != null) Button(onClick = action, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(R.string.scan_allow_camera)) }
    }
}
