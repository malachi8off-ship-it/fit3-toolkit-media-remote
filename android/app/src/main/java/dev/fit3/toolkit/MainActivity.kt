package dev.fit3.toolkit

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (perms.isNotEmpty()) registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}.launch(perms.toTypedArray())
        // A fresh start (not a rotation, not a restore after the system killed the app) forgets what was true last time: the ticks of the first step (the watch's battery, the firmware, Galaxy Wearable),
        // the connection test and the step the wizard stood at. The choices (options, languages, watch, files) stay.
        if (savedInstanceState == null) prefs(this).edit().remove("prep").remove("tested").putInt("step", 0).apply()
        enableEdgeToEdge()
        setContent { Fit3Theme { Surface(color = MaterialTheme.colorScheme.background) { App() } } }
    }
}

private fun prefs(c: Context) = c.getSharedPreferences("fit3", Context.MODE_PRIVATE)          // the watch's address stays here, on this phone only

/** On a tablet or a phone on its side the text stays in a column this wide instead of running along the whole screen */
private val MAX_WIDTH = 640.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App() {
    val ctx = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var picking by rememberSaveable { mutableStateOf(false) }
    var addr by remember { mutableStateOf(prefs(ctx).getString("addr", "") ?: "") }
    val tabs = listOf(R.string.tab_setup, R.string.tab_apps, R.string.tab_notes, R.string.tab_debug)
    val busy by Ops.busy.collectAsState(); val state by Ops.state.collectAsState(); val prog by Ops.progress.collectAsState()
    val ok = ADDR_RE.matches(addr); val setAddr = { a: String -> addr = a; prefs(ctx).edit().putString("addr", a).apply() }
    val up by Updater.state.collectAsState()
    LaunchedEffect(Unit) { if (prefs(ctx).getBoolean("autoupdate", false)) Updater.checkAtStart(ctx) }
    val big = largeFont; val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    // the bottom bar looks after the bottom inset itself; the keyboard lifts the page (and hides the bar), so a field being typed in is never under it
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // at a large font the pill already says what this is, and the title would be broken letter by letter
            if (!big) Text(stringResource(R.string.app_title), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            WatchPill(addr, setAddr, if (big) Modifier.weight(1f) else Modifier.widthIn(max = 220.dp)) { picking = true }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = MAX_WIDTH).fillMaxSize()) {
                (up as? UpState.Available)?.let { a -> if (tab != 3) Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Notice(Tone.Info, stringResource(R.string.upd_banner, a.info.version), action = { TextButton({ tab = 3 }) { Text(stringResource(R.string.upd_banner_go)) } })
                } }
                if (state is OpState.Running || state is OpState.Failed) Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    StatusCard(state, prog, onDismiss = { Ops.state.value = OpState.Idle }, onDetails = { tab = 3 })
                }
                if (tab == 0) Setup(addr, setAddr, ok, busy)          // the wizard has its own scrolling area and a bar of buttons below it
                else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when (tab) {
                        1 -> Apps(addr, setAddr, ok, busy) { picking = true }
                        2 -> Notes()
                        else -> Debug(addr, setAddr, ok, busy)
                    }
                }
            }
        }
        if (!keyboard) NavigationBar {
            tabs.forEachIndexed { i, t -> NavigationBarItem(tab == i, { tab = i }, icon = { NavIcon(i, tab == i) }, label = { Text(stringResource(t), maxLines = 1, overflow = TextOverflow.Ellipsis) }, alwaysShowLabel = true) }
        }
    }
    if (picking) DevicePickerDialog(addr, setAddr) { picking = false }
}
