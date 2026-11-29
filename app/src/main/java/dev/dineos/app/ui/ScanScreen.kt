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
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dineos.api.model.ReceiptOut
import dev.dineos.app.R
import dev.dineos.app.ui.theme.LocalTokens
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch

private val ReceiptDay = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

@Composable
private fun lucide(@DrawableRes id: Int) = ImageVector.vectorResource(id)

/** Owner on the floor, invoice in one hand: the tab is the camera, the shutter sits in the thumb
 * zone, and a photo is saved on the phone the moment it's taken, signal or not. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanScreen(vm: ReceiptsViewModel, onReceipts: () -> Unit) {
    val context = LocalContext.current
    val ui by vm.ui.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val hasCamera = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    var granted by remember { mutableStateOf(cameraAllowed(context)) }
    var asked by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        asked = true
    }
    // The system photo picker: no storage permission, and only the photo chosen is shared.
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) vm.add({ context.contentResolver.openInputStream(uri) ?: throw IOException("gone") })
    }
    // Asked on arrival: opening the Scan tab is asking for the camera. Re-read on resume, for
    // the owner coming back from turning it on in Settings.
    LaunchedEffect(Unit) { if (hasCamera && !granted && !asked) permission.launch(Manifest.permission.CAMERA) }
    LifecycleResumeEffect(Unit) {
        granted = cameraAllowed(context)
        onPauseOrDispose {}
    }
    WatchWhileStarted(vm)
    Notes(vm, snackbar)

    // CameraX's controller: preview, tap-to-focus and capture in one object, bound to this
    // screen's lifecycle, so the camera is released as soon as the tab is left.
    val owner = LocalLifecycleOwner.current
    val controller = remember { LifecycleCameraController(context).apply { setEnabledUseCases(CameraController.IMAGE_CAPTURE) } }
    val live = hasCamera && granted
    DisposableEffect(owner, live) {
        if (live) controller.bindToLifecycle(owner)
        onDispose { controller.unbind() }
    }
    var busy by remember { mutableStateOf(false) }
    val failed = stringResource(R.string.scan_capture_failed)
    val scope = rememberCoroutineScope()
    val take = {
        busy = true
        // Into the cache first; the repository then keeps an upright, size-capped copy.
        val file = File(context.cacheDir, "capture-${System.nanoTime()}.jpg")
        controller.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    busy = false
                    vm.add({ file.inputStream() }, then = { file.delete() })
                }

                override fun onError(exception: ImageCaptureException) {
                    busy = false
                    file.delete()
                    scope.launch { snackbar.showSnackbar(failed) }
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.scan_title)) },
                actions = { UploadStatus(ui, Modifier.padding(end = 16.dp)) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        // Landscape puts the controls beside the viewfinder, so the frame keeps its height.
        BoxWithConstraints(Modifier.padding(padding).fillMaxSize()) {
            val wide = maxWidth > maxHeight
            val finder = @Composable { m: Modifier ->
                Box(m.clip(RoundedCornerShape(16.dp)).background(LocalTokens.current.surfaceSunken)) {
                    when {
                        !hasCamera -> CameraOff(stringResource(R.string.scan_no_camera), action = null)
                        granted -> Viewfinder(controller)
                        else -> CameraOff(stringResource(R.string.scan_camera_off_body), action = {
                            val activity = context.findActivity()
                            if (!asked || activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == true) {
                                permission.launch(Manifest.permission.CAMERA)
                            } else {
                                // Denied for good: only Settings can turn it back on.
                                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                            }
                        })
                    }
                }
            }
            val gallery = @Composable { compact: Boolean ->
                SideAction(R.drawable.lucide_image, stringResource(R.string.scan_gallery), stringResource(R.string.scan_gallery_action), compact = compact) {
                    pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
            }
            val list = @Composable { compact: Boolean ->
                SideAction(R.drawable.lucide_receipt_text, stringResource(R.string.scan_receipts), badge = ui.toReview, compact = compact, onClick = onReceipts)
            }
            val shutter = @Composable { Shutter(enabled = live && !busy, busy = busy, onClick = take) }
            if (wide) {
                // Landscape is short: the shutter stays big, the two side actions go icon-only
                // beneath it (named for TalkBack), so nothing clips at large font sizes.
                Row(Modifier.fillMaxSize().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    finder(Modifier.weight(1f).fillMaxSize())
                    Column(
                        Modifier.fillMaxSize().weight(0.35f),
                        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        shutter()
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            gallery(true)
                            list(true)
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    finder(Modifier.weight(1f).fillMaxWidth())
                    Text(
                        stringResource(R.string.scan_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                        gallery(false)
                        shutter()
                        list(false)
                    }
                }
            }
        }
    }
}

/** Polls only while the app is on screen: a phone in a pocket doesn't keep asking the server. */
@Composable
private fun WatchWhileStarted(vm: ReceiptsViewModel) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) { owner.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.watch() } }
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

/** 80dp, ringed: the biggest target on the screen, where the thumb rests. */
@Composable
private fun Shutter(enabled: Boolean, busy: Boolean, onClick: () -> Unit) {
    val label = stringResource(R.string.scan_shutter)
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
        if (busy) CircularProgressIndicator(Modifier.size(28.dp), color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 3.dp)
        else Icon(lucide(R.drawable.lucide_camera), contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary)
    }
}

@Composable
private fun SideAction(@DrawableRes icon: Int, label: String, description: String = label, badge: Int = 0, compact: Boolean = false, onClick: () -> Unit) {
    Column(
        Modifier
            .widthIn(min = if (compact) 56.dp else 72.dp)
            .heightIn(min = if (compact) 56.dp else 64.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .then(if (compact) Modifier.semantics { contentDescription = label } else Modifier)
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        BadgedBox(badge = { if (badge > 0) Badge { Text("$badge") } }) {
            Icon(painterResource(icon), contentDescription = null)
        }
        if (!compact) Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
private fun CameraOff(body: String, action: (() -> Unit)?) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Icon(lucide(R.drawable.lucide_camera), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(32.dp))
        if (action != null) {
            Text(stringResource(R.string.scan_camera_off_title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
        }
        Text(body, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 360.dp))
        if (action != null) Button(onClick = action, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(R.string.scan_allow_camera)) }
    }
}

/** Photos still on the phone, said plainly; nothing when everything has gone up. */
@Composable
private fun UploadStatus(ui: ReceiptsUi, modifier: Modifier = Modifier) {
    if (ui.uploading == 0) return
    val tokens = LocalTokens.current
    if (ui.offline) {
        Status(lucide(R.drawable.lucide_cloud_off), pluralStringResource(R.plurals.scan_waiting_offline, ui.uploading, ui.uploading), tokens.warn, modifier, maxLines = 1)
    } else {
        Status(lucide(R.drawable.lucide_refresh_cw), pluralStringResource(R.plurals.scan_uploading, ui.uploading, ui.uploading), tokens.fgMuted, modifier, maxLines = 1)
    }
}

@Composable
private fun Notes(vm: ReceiptsViewModel, snackbar: SnackbarHostState) {
    val note by vm.note.collectAsStateWithLifecycle()
    val queued = stringResource(R.string.scan_queued)
    val unreadable = stringResource(R.string.scan_unreadable)
    LaunchedEffect(note) {
        val n = note ?: return@LaunchedEffect
        vm.noteShown()
        snackbar.showSnackbar(if (n == ScanNote.Queued) queued else unreadable)
    }
}

// ---- The receipts list ----

/** Recent receipts and where each one is: on the phone, being read, ready to review, saved. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiptsScreen(vm: ReceiptsViewModel, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    WatchWhileStarted(vm)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.receipts_title)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(painterResource(R.drawable.lucide_arrow_left), stringResource(R.string.back)) } },
            )
        },
    ) { padding ->
        PullToRefreshBox(isRefreshing = ui.refreshing && ui.receipts == null, onRefresh = vm::refresh, modifier = Modifier.padding(padding).fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                if (ui.offline) {
                    item(key = "offline") {
                        Status(lucide(R.drawable.lucide_cloud_off), stringResource(R.string.receipts_offline), LocalTokens.current.warn, Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
                    }
                }
                if (ui.uploading > 0) item(key = "phone") { OnPhoneRow(ui) }
                val list = ui.receipts.orEmpty()
                if (ui.receipts != null && list.isEmpty() && ui.uploading == 0) {
                    item(key = "empty") {
                        Text(stringResource(R.string.receipts_empty), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(20.dp))
                    }
                }
                items(list, key = { it.id.toString() }) { receipt ->
                    val openable = receipt.status == "parsed" || receipt.status == "confirmed"
                    ReceiptRow(receipt, onOpen = if (openable) ({ onOpen(receipt.id.toString()) }) else null)
                }
            }
        }
    }
}

@Composable
private fun OnPhoneRow(ui: ReceiptsUi) {
    val tokens = LocalTokens.current
    ListRow(
        title = pluralStringResource(R.plurals.scan_uploading, ui.uploading, ui.uploading),
        subtitle = stringResource(R.string.receipt_on_phone),
        onClick = null,
    ) {
        if (ui.offline) Status(lucide(R.drawable.lucide_cloud_off), stringResource(R.string.receipt_status_waiting), tokens.warn, maxLines = 1)
        else Status(lucide(R.drawable.lucide_loader_circle), stringResource(R.string.receipt_status_sending), tokens.fgMuted, maxLines = 1)
    }
}

@Composable
private fun ReceiptRow(receipt: ReceiptOut, onOpen: (() -> Unit)?) {
    val day = receipt.receiptDate?.let { LocalDate.parse(it) }
        ?: OffsetDateTime.parse(receipt.createdAt).atZoneSameInstant(ZoneId.systemDefault()).toLocalDate()
    val subtitle = listOfNotNull(ReceiptDay.format(day), receipt.totalCents?.let { money(it.toLong()) }).joinToString(" · ")
    ListRow(receipt.supplierName ?: stringResource(R.string.receipt_unnamed), subtitle, onOpen) { ReceiptStatus(receipt.status) }
}

@Composable
internal fun ReceiptStatus(status: String) {
    val tokens = LocalTokens.current
    when (status) {
        "parsed" -> Status(lucide(R.drawable.lucide_triangle_alert), stringResource(R.string.receipt_status_parsed), tokens.warn, maxLines = 1)
        "confirmed" -> Status(lucide(R.drawable.lucide_circle_check), stringResource(R.string.receipt_status_confirmed), tokens.ok, maxLines = 1)
        "failed" -> Status(lucide(R.drawable.lucide_circle_alert), stringResource(R.string.receipt_status_failed), tokens.danger, maxLines = 1)
        else -> Status(lucide(R.drawable.lucide_loader_circle), stringResource(R.string.receipt_status_reading), tokens.fgMuted, maxLines = 1)
    }
}

/** A 64dp row: title and subtitle on the left, status on the right; the whole row opens. */
@Composable
private fun ListRow(title: String, subtitle: String, onClick: (() -> Unit)?, trailing: @Composable () -> Unit) {
    val open = stringResource(R.string.receipt_open)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = open, onClick = onClick) else Modifier)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing()
    }
    HorizontalDivider()
}

@Composable
internal fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(onClick = onClick, modifier = modifier.heightIn(min = 56.dp)) { Text(text) }
}
