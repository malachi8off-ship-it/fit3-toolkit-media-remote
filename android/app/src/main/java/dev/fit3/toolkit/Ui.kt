package dev.fit3.toolkit

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

// ---- things several screens share

/** a Bluetooth address, AA:BB:CC:DD:EE:FF */
internal val ADDR_RE = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
internal fun phoneBattery(ctx: Context) = (ctx.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
internal val muted @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
/** the system font is much larger than normal: layouts that are tight at normal size give way (a button moves under its text, the title steps aside) */
internal val largeFont @Composable get() = LocalDensity.current.fontScale > 1.3f

// ---- buttons: every one is as wide as its column and at least 52 dp high (Android asks for 48)

private val tall = Modifier.fillMaxWidth().heightIn(min = 52.dp)
@Composable fun PrimaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) = Button(onClick, tall.then(modifier), enabled, content = content)
@Composable fun TonalButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) = FilledTonalButton(onClick, tall.then(modifier), enabled, content = content)
@Composable fun SecondaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) = OutlinedButton(onClick, tall.then(modifier), enabled, content = content)
@Composable fun DangerButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    Button(onClick, tall.then(modifier), enabled, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError), content = content)

/** The one action that finishes a step is filled, once it is done the same button turns tonal, so the screen never has two competing filled buttons (the Next button of the wizard takes over) */
@Composable fun StepAction(onClick: () -> Unit, primary: Boolean, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    if (primary) PrimaryButton(onClick, enabled = enabled, content = content) else TonalButton(onClick, enabled = enabled, content = content)

/** A button for the inside of a Notice: the card's own text colour as its fill and the page colour as its text, so it stands out from every tone (a tonal button would blend into the card) */
@Composable fun NoticeButton(onClick: () -> Unit, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    Button(onClick, tall, enabled, colors = ButtonDefaults.buttonColors(containerColor = LocalContentColor.current, contentColor = MaterialTheme.colorScheme.surface), content = content)

/** why the button above is greyed out; shown only while that is the case */
@Composable fun Why(@StringRes text: Int) = Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = muted)

// ---- notices

enum class Tone { Info, Good, Warn }

/** The mark of a notice, drawn (a glyph from a font may turn into a colour emoji, or be clipped at a large font size) */
@Composable
internal fun ToneIcon(tone: Tone, color: Color, iconSize: androidx.compose.ui.unit.Dp = 28.dp) {
    val name = stringResource(when (tone) { Tone.Info -> R.string.tone_info; Tone.Good -> R.string.tone_good; Tone.Warn -> R.string.tone_warn })
    Canvas(Modifier.size(iconSize).semantics { contentDescription = name }) {
        val w = 2.dp.toPx(); val s = size.width; val cap = StrokeCap.Round
        drawCircle(color, radius = s / 2 - w / 2, style = Stroke(w))
        when (tone) {
            Tone.Good -> { drawLine(color, Offset(s * .28f, s * .52f), Offset(s * .44f, s * .68f), w * 1.2f, cap); drawLine(color, Offset(s * .44f, s * .68f), Offset(s * .74f, s * .34f), w * 1.2f, cap) }
            Tone.Info -> { drawCircle(color, w * .7f, Offset(s / 2, s * .3f)); drawLine(color, Offset(s / 2, s * .46f), Offset(s / 2, s * .74f), w * 1.2f, cap) }
            Tone.Warn -> { drawLine(color, Offset(s / 2, s * .26f), Offset(s / 2, s * .56f), w * 1.2f, cap); drawCircle(color, w * .7f, Offset(s / 2, s * .72f)) }
        }
    }
}

/** A card with a drawn symbol: information, a success or a warning (a warning is announced when it appears). The meaning is in the words and the symbol as well, never only in the colour. */
@Composable
fun Notice(tone: Tone, title: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null, body: (@Composable ColumnScope.() -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    val (bg, fg) = when (tone) { Tone.Info -> c.secondaryContainer to c.onSecondaryContainer; Tone.Good -> c.primaryContainer to c.onPrimaryContainer; Tone.Warn -> c.errorContainer to c.onErrorContainer }
    Card(modifier.fillMaxWidth().semantics(mergeDescendants = true) { if (tone == Tone.Warn) liveRegion = LiveRegionMode.Polite }, colors = CardDefaults.cardColors(containerColor = bg, contentColor = fg)) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ToneIcon(tone, fg)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) { Text(title, style = MaterialTheme.typography.titleSmall); body?.invoke(this); action?.invoke() }
        }
    }
}

// ---- the bottom bar: where the thumb is

/** The four tab icons, drawn (Setup: a checklist, Apps: four tiles, Notes: a page with lines, Debug: angle brackets) */
@Composable
fun NavIcon(index: Int, selected: Boolean) {
    val col = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val w = 2.dp.toPx(); val u = size.width; val cap = StrokeCap.Round
        when (index) {
            0 -> for (k in 0..2) { val y = u * (.22f + .28f * k); drawCircle(col, w * .8f, Offset(u * .16f, y)); drawLine(col, Offset(u * .38f, y), Offset(u * .88f, y), w, cap) }
            1 -> for (k in 0..3) { val x = u * (.12f + .42f * (k % 2)); val y = u * (.12f + .42f * (k / 2)); drawRoundRect(col, Offset(x, y), androidx.compose.ui.geometry.Size(u * .34f, u * .34f), androidx.compose.ui.geometry.CornerRadius(w), style = if (selected) androidx.compose.ui.graphics.drawscope.Fill else Stroke(w)) }
            2 -> {
                drawRoundRect(col, Offset(u * .18f, u * .12f), androidx.compose.ui.geometry.Size(u * .64f, u * .76f), androidx.compose.ui.geometry.CornerRadius(w), style = Stroke(w))
                for (k in 0..2) { val y = u * (.34f + .16f * k); drawLine(col, Offset(u * .32f, y), Offset(u * .68f, y), w, cap) }
            }
            else -> {
                drawLine(col, Offset(u * .32f, u * .25f), Offset(u * .1f, u * .5f), w, cap); drawLine(col, Offset(u * .1f, u * .5f), Offset(u * .32f, u * .75f), w, cap)
                drawLine(col, Offset(u * .68f, u * .25f), Offset(u * .9f, u * .5f), w, cap); drawLine(col, Offset(u * .9f, u * .5f), Offset(u * .68f, u * .75f), w, cap)
                drawLine(col, Offset(u * .56f, u * .2f), Offset(u * .44f, u * .8f), w, cap)
            }
        }
    }
}

// ---- a row of a list of apps

/**
 * One row of a list of apps, for the installed ones and the examples alike, so they have the same height rules, the same distance from the dividers and the same button: a title, an optional second line
 * and an action of one width (ROW_BUTTON_WIDTH) at the right. At a large font the action goes under the text and takes the whole width. The divider belongs to the row, so every row has the same room above and below it.
 */
internal val ROW_BUTTON_WIDTH = 112.dp
@Composable
fun AppRow(title: String, subtitle: String?, first: Boolean, action: @Composable (Modifier) -> Unit) {
    if (!first) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
    val text: @Composable ColumnScope.() -> Unit = { Text(title, style = MaterialTheme.typography.titleSmall); if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = muted) }
    if (largeFont) Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { Column(verticalArrangement = Arrangement.spacedBy(2.dp), content = text); action(Modifier.fillMaxWidth()) }
    else Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp), content = text); action(Modifier.width(ROW_BUTTON_WIDTH))
    }
}

// ---- the wizard's progress

/** The wizard's place: one bar segment per step (done, current, to do), the step's number and its name. No fixed-size circles, so nothing is clipped at a large font size or on a narrow screen. */
@Composable
fun Stepper(names: List<String>, current: Int) {
    val c = MaterialTheme.colorScheme
    val desc = stringResource(R.string.step_of_names, current + 1, names.size, names[current])
    Column(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = desc; heading() }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            names.indices.forEach { i ->
                Box(Modifier.weight(1f).height(if (i == current) 10.dp else 6.dp).background(if (i <= current) c.primary else c.outlineVariant, CircleShape))
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(names[current], Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.step_short, current + 1, names.size), Modifier.padding(bottom = 4.dp), style = MaterialTheme.typography.labelLarge, color = c.onSurfaceVariant)
        }
    }
}

/**
 * The running operation, or the failure of the last one. A failure stays until it is dismissed, it can take you to the log, and it is announced to TalkBack. A finished operation is shown by the screen itself.
 */
@Composable
fun StatusCard(state: OpState, progress: Triple<String, Long, Long>?, onDismiss: () -> Unit, onDetails: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val failed = state as? OpState.Failed
    if (state !is OpState.Running && failed == null) return
    val fg = if (failed != null) c.onErrorContainer else c.onSurfaceVariant
    Card(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = if (failed != null) LiveRegionMode.Assertive else LiveRegionMode.Polite },
        colors = CardDefaults.cardColors(containerColor = if (failed != null) c.errorContainer else c.surfaceVariant, contentColor = fg)) {
        Column(Modifier.padding(start = 12.dp, end = 4.dp, top = 12.dp, bottom = if (failed != null) 0.dp else 12.dp).padding(end = if (failed != null) 0.dp else 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (failed != null) {
                Text(if (failed.subject != null) stringResource(R.string.op_failed_named, stringResource(failed.kind.label), failed.subject) else stringResource(R.string.op_failed, stringResource(failed.kind.label)), Modifier.padding(end = 8.dp), style = MaterialTheme.typography.titleSmall)
                if (failed.message.isNotEmpty()) Text(failed.message, Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onDetails) { Text(stringResource(R.string.op_details)) }
                    TextButton(onDismiss) { Text(stringResource(R.string.op_dismiss)) }
                }
            } else {
                val kind = (state as OpState.Running).kind
                val subject = state.subject
                Text(if (subject != null) stringResource(R.string.op_running_named, stringResource(kind.label), subject) else stringResource(R.string.op_running, stringResource(kind.label)), style = MaterialTheme.typography.bodyMedium)
                if (progress == null || progress.third <= 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                else { val (l, d, t) = progress; LinearProgressIndicator(progress = { d.toFloat() / t }, Modifier.fillMaxWidth()); Text("$l ${d * 100 / t} %  ($d / $t B)", style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
}

/** the same, small, for a list that is being (re)read: grey bars that breathe instead of an empty space or a stale "not read yet" */
@Composable
fun SkeletonRows(count: Int) {
    val a by rememberInfiniteTransition(label = "skeleton").animateFloat(.25f, .7f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "alpha")
    val bar = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(16.dp).graphicsLayer { alpha = a }.clearAndSetSemantics { }, verticalArrangement = Arrangement.spacedBy(18.dp)) {
        repeat(count) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.fillMaxWidth(.5f).height(14.dp).background(bar, MaterialTheme.shapes.small))
                Box(Modifier.fillMaxWidth(.3f).height(10.dp).background(bar, MaterialTheme.shapes.small))
            }
        }
    }
}

// ---- small building blocks

/** A route through the watch's menus, e.g. Settings > General > Reset, as chips joined by drawn chevrons (no text arrows). A segment wraps only when it is wider than the whole screen. Read out as "Settings, then General, then Reset". */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MenuPath(vararg parts: String) {
    val c = MaterialTheme.colorScheme
    val joined = parts.joinToString(stringResource(R.string.path_then))
    FlowRow(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = joined }, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        parts.forEachIndexed { i, p ->
            if (i > 0) Canvas(Modifier.align(Alignment.CenterVertically).padding(horizontal = 2.dp).size(12.dp)) {
                val w = 1.8.dp.toPx(); drawLine(c.onSurfaceVariant, Offset(size.width * .3f, size.height * .15f), Offset(size.width * .75f, size.height * .5f), w, StrokeCap.Round)
                drawLine(c.onSurfaceVariant, Offset(size.width * .75f, size.height * .5f), Offset(size.width * .3f, size.height * .85f), w, StrokeCap.Round)
            }
            Surface(shape = MaterialTheme.shapes.small, color = c.surfaceVariant, contentColor = c.onSurfaceVariant) { Text(p, Modifier.padding(horizontal = 8.dp, vertical = 5.dp), style = MaterialTheme.typography.labelMedium) }
        }
    }
}

/** a checkbox whose whole row is the touch target */
@Composable
fun CheckRow(checked: Boolean, onChange: (Boolean) -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = onChange), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Checkbox(checked, null, Modifier.padding(top = 4.dp)); Column(Modifier.padding(top = 12.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

/** a list item with a drawn dot instead of a text bullet */
@Composable
fun Bullet(text: String, content: (@Composable ColumnScope.() -> Unit)? = null) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.padding(top = 9.dp).size(6.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { Text(text, style = MaterialTheme.typography.bodyMedium); content?.invoke(this) }
    }
}

/** a label with a switch, the whole row is the touch target */
@Composable
fun SwitchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit, caption: String? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 6.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) { Text(title, style = MaterialTheme.typography.titleSmall); if (caption != null) Text(caption, style = MaterialTheme.typography.bodySmall, color = muted) }
        Switch(checked, null)
    }
}

/** A titled card whose body folds away: the Debug tab keeps its rarely used tools one tap from sight instead of one long scroll */
@Composable
fun Section(title: String, expanded: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(expanded) }; val c = MaterialTheme.colorScheme
    val state = stringResource(if (open) R.string.state_expanded else R.string.state_collapsed)
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = c.surfaceContainer, contentColor = c.onSurface)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics { stateDescription = state }.clickable(role = Role.Button, onClickLabel = stringResource(if (open) R.string.collapse else R.string.expand)) { open = !open }.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            Canvas(Modifier.size(14.dp)) {
                val w = 2.dp.toPx(); val y0 = if (open) size.height * .7f else size.height * .3f; val y1 = if (open) size.height * .3f else size.height * .7f
                drawLine(c.onSurfaceVariant, Offset(size.width * .1f, y0), Offset(size.width * .5f, y1), w, StrokeCap.Round); drawLine(c.onSurfaceVariant, Offset(size.width * .5f, y1), Offset(size.width * .9f, y0), w, StrokeCap.Round)
            }
        }
        AnimatedVisibility(open) { Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content) }
    }
}

/** a heading with an optional action at its right */
@Composable
fun Heading(title: String, action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) { Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium); action?.invoke() }
}

/** a SHA-256 in groups of eight (it wraps between groups, never inside one), in a monospace font, with a button that copies the plain hash */
@Composable
fun HashText(hex: String) {
    val ctx = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(hex.chunked(8).joinToString(" "), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
        TextButton({ (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("sha256", hex)) }) { Text(stringResource(R.string.copy)) }
    }
}

// ---- the watch: a pill in the header and the list of paired devices

@SuppressLint("MissingPermission")
internal fun bondedDevices(ctx: Context): List<BluetoothDevice> =
    try { (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bondedDevices?.toList() ?: emptyList() } catch (_: SecurityException) { emptyList() }

private val FIT_NAME = Regex("galaxy\\s*fit|fit\\s*3", RegexOption.IGNORE_CASE)

/** The chosen watch, always in sight at the top: a dot (chosen or not), its name, and a tap opens the list of paired devices. The one Galaxy Fit is chosen when nothing is chosen yet. */
@SuppressLint("MissingPermission")
@Composable
fun WatchPill(addr: String, setAddr: (String) -> Unit, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val bonded = remember(addr) { bondedDevices(ctx) }
    LaunchedEffect(bonded.size) { val fits = bonded.filter { FIT_NAME.containsMatchIn(it.name ?: "") }; if (addr.isEmpty() && fits.size == 1) setAddr(fits[0].address) }
    val c = MaterialTheme.colorScheme; val name = bonded.firstOrNull { it.address == addr }?.name ?: addr.ifEmpty { null }
    val label = name ?: stringResource(R.string.watch_choose)
    val change = stringResource(R.string.watch_change)
    Row(modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = change, onClick = onClick).background(c.surfaceContainerHigh).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(10.dp).background(if (name != null) c.primary else c.outline, CircleShape))
        Text(label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The watch as a card with a Change button (where the screen explains how to pair it) */
@Composable
fun DevicePicker(addr: String, set: (String) -> Unit) {
    val ctx = LocalContext.current; var open by rememberSaveable { mutableStateOf(false) }
    val chosen = remember(addr, open) { bondedDevices(ctx).firstOrNull { it.address == addr } }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant, contentColor = MaterialTheme.colorScheme.onSurfaceVariant)) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.watch), style = MaterialTheme.typography.labelMedium)
                Text(chosen?.name ?: if (addr.isEmpty()) stringResource(R.string.none_chosen) else addr, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            TextButton({ open = true }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.change)) }
        }
    }
    if (open) DevicePickerDialog(addr, set) { open = false }
}

/** The paired devices: the ones named like a Galaxy Fit first, the rest under their own heading, so the list never pushes a button off the screen */
@Composable
fun DevicePickerDialog(addr: String, set: (String) -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current; var refresh by remember { mutableIntStateOf(0) }
    val bonded = remember(refresh) { bondedDevices(ctx) }
    val (fits, others) = bonded.sortedBy { (it.name ?: it.address).lowercase() }.partition { FIT_NAME.containsMatchIn(it.name ?: "") }
    @Composable fun entry(d: BluetoothDevice) = Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).selectable(d.address == addr, role = Role.RadioButton, onClick = { set(d.address); onDismiss() }), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RadioButton(d.address == addr, null); Text(d.name ?: d.address, style = MaterialTheme.typography.bodyLarge) }
    AlertDialog(onDismiss, title = { Text(stringResource(R.string.paired_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (bonded.isEmpty()) Text(stringResource(R.string.paired_none), style = MaterialTheme.typography.bodySmall, color = muted)
                else if (fits.isEmpty()) Text(stringResource(R.string.paired_no_fit), style = MaterialTheme.typography.bodySmall, color = muted)
                fits.forEach { entry(it) }
                if (others.isNotEmpty()) { Text(stringResource(R.string.paired_others), Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge, color = muted); others.forEach { entry(it) } }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.close)) } }, dismissButton = { TextButton({ refresh++ }) { Text(stringResource(R.string.refresh)) } })
}

// ---- the two dialogs in front of an update of the watch, shared by the wizard and the Debug tab

/** stage 0: closed, 1: "Start the update?", 2: "Type FLASH". The typed word is capitals only on the keyboard, no auto-correct, the field has the focus at once, and the reason the button is off is written under it. */
@Composable
fun FlashConfirm(stage: Int, setStage: (Int) -> Unit, compareFirst: Boolean, onFlash: () -> Unit) {
    val ctx = LocalContext.current; val battery = phoneBattery(ctx)
    if (stage == 1) AlertDialog({ setStage(0) }, title = { Text(stringResource(R.string.flash_title)) },
        text = { Text(stringResource(if (compareFirst) R.string.flash_body_compare else R.string.flash_body, battery)) },
        confirmButton = { TextButton({ setStage(2) }) { Text(stringResource(R.string.continue_)) } }, dismissButton = { TextButton({ setStage(0) }) { Text(stringResource(R.string.cancel)) } })
    if (stage == 2) {
        var typed by rememberSaveable { mutableStateOf("") }; val focus = remember { FocusRequester() }
        val lowBattery = battery < 30; val valid = typed.trim() == "FLASH" && !lowBattery
        val go = { if (valid) { setStage(0); onFlash() } }
        AlertDialog({ setStage(0) }, title = { Text(stringResource(R.string.flash_type_title)) },
            text = {
                LaunchedEffect(Unit) { focus.requestFocus() }          // here, after the field has its FocusRequester
                OutlinedTextField(typed, { typed = it }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true, isError = lowBattery,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { go() }),
                    supportingText = { Text(if (lowBattery) stringResource(R.string.flash_low_battery, battery) else stringResource(R.string.flash_type_hint)) })
            },
            confirmButton = { TextButton({ go() }, enabled = valid) { Text(stringResource(R.string.flash_go)) } }, dismissButton = { TextButton({ setStage(0) }) { Text(stringResource(R.string.cancel)) } })
    }
}
