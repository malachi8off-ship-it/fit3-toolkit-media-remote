package dev.fit3.toolkit

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** an .f3x file the user picked: what it is called on the watch, the bytes, and a one-line description */
private class Picked(val name: String, val data: ByteArray, val detail: String)

/**
 * The Apps tab: what is on the watch, the example apps built into this app, and any .f3x file. Everything here needs the watch connected and the toolkit's firmware on it.
 * The list has its own four states: not read yet, being read (grey bars that breathe), failed (with a Retry), and the list itself.
 */
@Composable
fun Apps(addr: String, setAddr: (String) -> Unit, ok: Boolean, busy: Boolean, onPickWatch: () -> Unit) {
    val ctx = LocalContext.current; val slots by Ops.slots.collectAsState(); val bundled = remember { Ops.bundledApps(ctx) }
    val state by Ops.state.collectAsState(); val st = state
    var picked by remember { mutableStateOf<Picked?>(null) }; var removing by rememberSaveable { mutableIntStateOf(-1) }; var error by remember { mutableStateOf("") }
    val unknownError = stringResource(R.string.unknown_error)
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        val data = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        try { val (n, img, rel) = Ops.checkF3x(ctx, data); picked = Picked(n, data, ctx.getString(R.string.own_detail, data.size / 1000.0, rel)); error = "" }
        catch (e: Exception) { picked = null; error = e.message?.lineSequence()?.firstOrNull() ?: unknownError }
    }
    val installed = slots.mapIndexedNotNull { i, s -> if (s.isNotEmpty() && s != "free") i to s else null }
    val names = installed.map { it.second }.toSet()
    // reading the list is also the last step of an install and of a remove
    val reading = st is OpState.Running && (st.kind == OpKind.ListApps || st.kind == OpKind.Install || st.kind == OpKind.Update || st.kind == OpKind.Remove)
    val readFailed = st is OpState.Failed && st.kind == OpKind.ListApps
    val read = { OpService.run(ctx) { Ops.listSlots(ctx, addr) } }

    if (!ok) Notice(Tone.Info, stringResource(R.string.apps_choose_first), action = { NoticeButton(onPickWatch) { Text(stringResource(R.string.watch_choose_btn)) } }) { Text(stringResource(R.string.apps_choose_body), style = MaterialTheme.typography.bodySmall) }

    Heading(stringResource(R.string.apps_on_watch)) { if (slots.isNotEmpty()) TextButton({ read() }, Modifier.heightIn(min = 48.dp), enabled = ok && !busy) { Text(stringResource(R.string.refresh)) } }
    if (slots.isEmpty()) {
        if (reading) Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Text(stringResource(R.string.apps_reading), Modifier.padding(start = 16.dp, top = 16.dp), style = MaterialTheme.typography.bodyMedium, color = muted); SkeletonRows(3)
        }
        else if (readFailed) Notice(Tone.Warn, stringResource(R.string.apps_read_failed), action = { NoticeButton({ read() }, enabled = ok && !busy) { Text(stringResource(R.string.retry)) } }) {
            Text((st as OpState.Failed).message.ifEmpty { stringResource(R.string.apps_read_failed_body) }, style = MaterialTheme.typography.bodySmall) }
        else Notice(Tone.Info, stringResource(R.string.apps_not_read), action = { NoticeButton({ read() }, enabled = ok && !busy) { Text(stringResource(R.string.apps_read)) } }) { Text(stringResource(R.string.apps_not_read_body), style = MaterialTheme.typography.bodySmall) }
    } else Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Box(Modifier.fillMaxWidth().height(4.dp)) { if (reading) LinearProgressIndicator(Modifier.fillMaxWidth()) }          // the same strip above and below the rows, so the list does not jump while it is read
        Column(Modifier.alpha(if (reading) .5f else 1f)) {
            if (installed.isEmpty()) Text(stringResource(R.string.apps_none), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
            installed.forEachIndexed { k, (slot, name) ->
                AppRow(name, stringResource(R.string.apps_slot, slot + 1, slots.size), k == 0) { m ->
                    OutlinedButton({ removing = slot }, m.heightIn(min = 48.dp), enabled = ok && !busy, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.remove)) }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
    }

    if (bundled.isNotEmpty()) {
        Heading(stringResource(R.string.apps_examples))
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            bundled.forEachIndexed { k, app ->
                val update = app.name in names
                AppRow(app.name, if (app.description != 0) stringResource(app.description) else null, k == 0) { m ->
                    FilledTonalButton({ OpService.run(ctx) { Ops.install(ctx, addr, Ops.readAsset(ctx, app.asset), app.name, -1, false, update = update) } }, m.heightIn(min = 48.dp), enabled = ok && !busy) { Text(stringResource(if (update) R.string.update else R.string.install)) }
                }
            }
        }
    }

    Heading(stringResource(R.string.apps_own))
    Text(stringResource(R.string.apps_own_body), style = MaterialTheme.typography.bodySmall, color = muted)
    SecondaryButton({ pick.launch(arrayOf("*/*")) }, enabled = !busy) { Text(stringResource(R.string.apps_choose_f3x)) }
    if (error.isNotEmpty()) Notice(Tone.Warn, stringResource(R.string.apps_not_for_fw)) { Text(error, style = MaterialTheme.typography.bodySmall) }
    picked?.let { p ->
        Notice(Tone.Good, p.name) { Text(stringResource(R.string.apps_checks_passed, p.detail), style = MaterialTheme.typography.bodySmall) }
        PrimaryButton({ OpService.run(ctx) { Ops.install(ctx, addr, p.data, p.name, -1, false, update = p.name in names) } }, enabled = ok && !busy) { Text(stringResource(if (p.name in names) R.string.update_named else R.string.install_named, p.name)) }
    }

    if (removing >= 0) AlertDialog({ removing = -1 }, title = { Text(stringResource(R.string.remove_title, slots.getOrNull(removing) ?: stringResource(R.string.remove_app))) }, text = { Text(stringResource(R.string.remove_body)) },
        confirmButton = { TextButton({ val s = removing; removing = -1; OpService.run(ctx) { Ops.remove(ctx, addr, s, slots.getOrNull(s)) } }) { Text(stringResource(R.string.remove)) } }, dismissButton = { TextButton({ removing = -1 }) { Text(stringResource(R.string.cancel)) } })

    MediaBridgeSection()
}

@Composable
private fun MediaBridgeSection() {
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val bridge by MediaBridgeService.status.collectAsState()
    var listenerOk by remember { mutableStateOf(MediaBridgeNotificationListener.isEnabled(ctx)) }

    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) {
                listenerOk = MediaBridgeNotificationListener.isEnabled(ctx)
                MediaBridgeService.refreshFromListener(ctx)
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    Heading(stringResource(R.string.bridge_heading))
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SwitchRow(
                title = stringResource(R.string.bridge_toggle),
                checked = bridge.running,
                onChange = { on -> if (on) MediaBridgeService.start(ctx) else MediaBridgeService.stop(ctx) },
                caption = stringResource(R.string.bridge_toggle_caption)
            )
            if (!listenerOk) {
                Notice(Tone.Warn, stringResource(R.string.bridge_notif_needed), action = {
                    NoticeButton({ ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) {
                        Text(stringResource(R.string.bridge_notif_btn))
                    }
                }) {
                    Text(stringResource(R.string.bridge_notif_needed_body), style = MaterialTheme.typography.bodySmall)
                }
            }
            val budText = when {
                bridge.earbudName != null && bridge.earbudBattery in 0..100 -> "${bridge.earbudName} (${bridge.earbudBattery}%)"
                bridge.earbudName != null -> "${bridge.earbudName} (--%)"
                else -> stringResource(R.string.bridge_earbuds_none)
            }
            Text(stringResource(R.string.bridge_earbuds, budText), style = MaterialTheme.typography.bodySmall)
            val mediaText = when {
                bridge.title.isNotEmpty() -> {
                    val state = if (bridge.playing) "Playing" else "Paused"
                    val base = if (bridge.artist.isNotEmpty()) "${bridge.title} - ${bridge.artist}" else bridge.title
                    "$state: $base"
                }
                else -> stringResource(R.string.bridge_media_none)
            }
            Text(stringResource(R.string.bridge_media, mediaText), style = MaterialTheme.typography.bodySmall, color = muted)
            bridge.lastCommand?.let {
                Text(stringResource(R.string.bridge_last_cmd, it), style = MaterialTheme.typography.labelSmall, color = muted)
            }
            bridge.lastError?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TonalButton({ MediaBridgeService.syncNow(ctx) }, Modifier.weight(1f), enabled = bridge.running) {
                    Text(stringResource(R.string.bridge_sync_btn))
                }
                SecondaryButton({
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
                }, Modifier.weight(1f)) {
                    Text(stringResource(R.string.bridge_battery_btn))
                }
            }
        }
    }
}
