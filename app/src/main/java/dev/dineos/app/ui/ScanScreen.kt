package dev.dineos.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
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
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dineos.api.model.ReceiptOut
import dev.dineos.app.R
import dev.dineos.app.data.UploadFailure
import dev.dineos.app.ui.theme.LocalTokens
import dev.dineos.app.ui.theme.Motion
import dev.dineos.app.ui.theme.reducedMotion
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ScannedAt = DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT)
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
    val camera = rememberCamera()
    // The system photo picker: no storage permission, and only the photo chosen is shared.
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) vm.add({ context.contentResolver.openInputStream(uri) ?: throw IOException("gone") })
    }
    WatchWhileStarted(vm)
    Notes(vm, snackbar)

    val failed = stringResource(R.string.scan_capture_failed)
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    var shot by remember { mutableStateOf<ImageBitmap?>(null) }
    // Into the cache first; the repository then keeps an upright, size-capped copy. The shutter
    // stays off until that copy is queued, so a second tap can't scan the same invoice twice.
    val take = {
        if (!camera.busy) haptics.confirm()
        camera.take(
            holdUntilDone = true,
            onSaved = { file ->
                scope.launch { shot = withContext(Dispatchers.IO) { thumbnail(file) } }
                vm.add({ file.inputStream() }, then = { file.delete(); camera.done() })
            },
            onError = {
                haptics.reject()
                scope.launch { snackbar.showSnackbar(failed) }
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
            val finder = @Composable { m: Modifier -> CameraFinder(camera, m) { CaptureFreeze(shot, onGone = { shot = null }) } }
            val gallery = @Composable { compact: Boolean ->
                SideAction(R.drawable.lucide_image, stringResource(R.string.scan_gallery), stringResource(R.string.scan_gallery_action), compact = compact) {
                    pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
            }
            // Staff have no receipts list: an empty slot keeps the shutter centered.
            val list = @Composable { compact: Boolean ->
                if (ui.canReview) SideAction(R.drawable.lucide_receipt_text, stringResource(R.string.scan_receipts), badge = ui.toReview.takeIf { it > 0 } ?: ui.reading, compact = compact, onClick = onReceipts)
                else if (!compact) Spacer(Modifier.width(72.dp))
            }
            val shutter = @Composable { Shutter(camera, onClick = take) }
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
                        stringResource(if (ui.canReview) R.string.scan_hint else R.string.scan_hint_staff),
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

/** The shutter's answer, on the picture itself: a quick white flash, then the frame just taken
 * shrinks toward the Receipts button and is gone. Reduced motion leaves only the haptic. */
@Composable
private fun CaptureFreeze(shot: ImageBitmap?, onGone: () -> Unit) {
    val still = reducedMotion()
    val flash = remember { Animatable(0f) }
    val shrink = remember { Animatable(1f) }
    LaunchedEffect(shot) {
        if (shot == null) return@LaunchedEffect
        if (still) {
            onGone()
            return@LaunchedEffect
        }
        shrink.snapTo(1f)
        flash.snapTo(0.85f)
        flash.animateTo(0f, tween(140, easing = Motion.easeOut))
        shrink.animateTo(0.12f, tween(380, easing = Motion.easeOut))
        onGone()
    }
    if (shot == null || still) return
    Box(Modifier.fillMaxSize()) {
        Image(
            shot,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = shrink.value
                scaleY = shrink.value
                alpha = if (shrink.value > 0.9f) 1f else shrink.value / 0.9f + 0.2f
                transformOrigin = TransformOrigin(0.95f, 1.02f)
            },
        )
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = flash.value }.background(Color.White))
    }
}

/** A small copy of the photo just taken, for [CaptureFreeze]; null if it can't be read. */
private fun thumbnail(file: File): ImageBitmap? = runCatching {
    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 8 })?.asImageBitmap()
}.getOrNull()

/** Polls only while the app is on screen: a phone in a pocket doesn't keep asking the server. */
@Composable
private fun WatchWhileStarted(vm: ReceiptsViewModel) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) { owner.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.watch() } }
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

/** Photos still on the phone, said plainly; nothing when everything has gone up. */
@Composable
private fun UploadStatus(ui: ReceiptsUi, modifier: Modifier = Modifier) {
    if (ui.uploading == 0) return
    val tokens = LocalTokens.current
    if (ui.offline) {
        Status(lucide(R.drawable.lucide_cloud_off), pluralStringResource(R.plurals.scan_waiting_offline, ui.uploading, ui.uploading), tokens.warn, modifier, maxLines = 1)
    } else if (ui.failure != null) {
        // Online, yet the photo didn't go: say why, so the retry doesn't look like a hang.
        Status(lucide(R.drawable.lucide_cloud_off), uploadFailureText(ui.failure), tokens.warn, modifier, maxLines = 2)
    } else {
        Status(lucide(R.drawable.lucide_refresh_cw), pluralStringResource(R.plurals.scan_uploading, ui.uploading, ui.uploading), tokens.fgMuted, modifier, maxLines = 1)
    }
}

@Composable
private fun Notes(vm: ReceiptsViewModel, snackbar: SnackbarHostState) {
    val note by vm.note.collectAsStateWithLifecycle()
    val queued = stringResource(R.string.scan_queued)
    val unreadable = stringResource(R.string.scan_unreadable)
    val sent = stringResource(R.string.scan_sent)
    LaunchedEffect(note) {
        val n = note ?: return@LaunchedEffect
        vm.noteShown()
        snackbar.showSnackbar(when (n) { ScanNote.Queued -> queued; ScanNote.Unreadable -> unreadable; ScanNote.Sent -> sent })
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
                    ReceiptRow(
                        receipt,
                        stuck = receipt.id.toString() in ui.stuck,
                        onOpen = if (openable) ({ onOpen(receipt.id.toString()) }) else null,
                        onCheckAgain = vm::refresh,
                        onRetry = { vm.retry(receipt) },
                    )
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
        // Why the last try failed, when it did: a retry that says nothing looks like a hang.
        subtitle = ui.failure?.let { uploadFailureText(it) } ?: stringResource(R.string.receipt_on_phone),
        onClick = null,
    ) {
        if (ui.offline) Status(lucide(R.drawable.lucide_cloud_off), stringResource(R.string.receipt_status_waiting), tokens.warn, maxLines = 1)
        else Status(lucide(R.drawable.lucide_loader_circle), stringResource(R.string.receipt_status_sending), tokens.fgMuted, maxLines = 1)
    }
}

@Composable
private fun uploadFailureText(failure: UploadFailure): String = when (failure.kind) {
    UploadFailure.Kind.Unreachable -> stringResource(R.string.upload_failed_unreachable)
    UploadFailure.Kind.Timeout -> stringResource(R.string.upload_failed_timeout)
    UploadFailure.Kind.Storage -> stringResource(R.string.upload_failed_storage, failure.code ?: 0)
    UploadFailure.Kind.Server -> stringResource(R.string.upload_failed_server, failure.code ?: 0)
    UploadFailure.Kind.Other -> stringResource(R.string.upload_failed_other)
}

@Composable
private fun ReceiptRow(receipt: ReceiptOut, stuck: Boolean, onOpen: (() -> Unit)?, onCheckAgain: () -> Unit, onRetry: () -> Unit) {
    val zone = ZoneId.systemDefault()
    val created = OffsetDateTime.parse(receipt.createdAt).atZoneSameInstant(zone)
    val day = receipt.receiptDate?.let { LocalDate.parse(it) } ?: created.toLocalDate()
    val subtitle = when {
        stuck -> stringResource(R.string.receipt_slow_body)
        // The server's own sentence (it says what to do); the generic one for an older server.
        receipt.status == "failed" -> receipt.failureReason ?: stringResource(R.string.receipt_failed_body)
        else -> listOfNotNull(ReceiptDay.format(day), receipt.totalCents?.let { money(it.toLong()) }).joinToString(" · ")
    }
    // A receipt nobody has read yet has no supplier: say when it was scanned instead.
    val title = receipt.supplierName ?: stringResource(R.string.receipt_scanned_at, ScannedAt.format(created))
    val action = when {
        stuck -> stringResource(R.string.receipt_check_again) to onCheckAgain
        receipt.status == "failed" -> stringResource(R.string.receipt_try_again) to onRetry
        else -> null
    }
    ListRow(title, subtitle, onOpen, action = action) { ReceiptStatus(receipt.status, stuck) }
}

@Composable
internal fun ReceiptStatus(status: String, stuck: Boolean = false) {
    val tokens = LocalTokens.current
    when {
        status == "parsed" -> Status(lucide(R.drawable.lucide_triangle_alert), stringResource(R.string.receipt_status_parsed), tokens.warn, maxLines = 1)
        status == "confirmed" -> Status(lucide(R.drawable.lucide_circle_check), stringResource(R.string.receipt_status_confirmed), tokens.ok, maxLines = 1)
        status == "failed" -> Status(lucide(R.drawable.lucide_circle_alert), stringResource(R.string.receipt_status_failed), tokens.danger, maxLines = 1)
        stuck -> Status(lucide(R.drawable.lucide_triangle_alert), stringResource(R.string.receipt_status_slow), tokens.warn, maxLines = 1)
        else -> Status(lucide(R.drawable.lucide_loader_circle), stringResource(R.string.receipt_status_reading), tokens.fgMuted, maxLines = 1)
    }
}

/** A 64dp row: title and subtitle on the left, status on the right; the whole row opens. */
@Composable
private fun ListRow(title: String, subtitle: String, onClick: (() -> Unit)?, action: Pair<String, () -> Unit>? = null, trailing: @Composable () -> Unit) {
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
            // A row that can't be opened says what to do instead: the way out is on the row.
            action?.let { (label, run) -> TextButton(onClick = run, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) } }
        }
        trailing()
    }
    HorizontalDivider()
}

@Composable
internal fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(onClick = onClick, modifier = modifier.heightIn(min = 56.dp)) { Text(text) }
}
