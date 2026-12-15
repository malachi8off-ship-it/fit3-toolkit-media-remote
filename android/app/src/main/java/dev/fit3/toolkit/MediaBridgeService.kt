package dev.fit3.toolkit

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.Normalizer

data class BridgeStatus(
    val running: Boolean = false,
    val listenerEnabled: Boolean = false,
    val earbudName: String? = null,
    val earbudBattery: Int = -1,
    val title: String = "",
    val artist: String = "",
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val lastCommand: String? = null,
    val lastError: String? = null
)

/**
 * Keeps the Media Session + Bluetooth headset battery bridge alive in the foreground and syncs
 * compact media state to the Galaxy Fit3 via a RemoteInput-enabled notification.
 */
@SuppressLint("MissingPermission")
class MediaBridgeService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private var a2dpProxy: BluetoothA2dp? = null
    private var headsetProxy: BluetoothHeadset? = null
    private var btAdapter: BluetoothAdapter? = null
    private var btReceiverRegistered = false

    private val audioBatteries = linkedMapOf<String, Pair<String, Int>>()
    private var lastPostedHeader = ""
    private var lastPostedBody = ""
    private var lastPostedAtMs = 0L

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        bindController(pickController(controllers))
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) { updateMediaState(forcePush = false) }
        override fun onMetadataChanged(metadata: MediaMetadata?) { updateMediaState(forcePush = false) }
        override fun onSessionDestroyed() { refreshSessions() }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val dev = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            when (intent.action) {
                ACTION_BATTERY_LEVEL_CHANGED -> {
                    val level = intent.getIntExtra(EXTRA_BATTERY_LEVEL, -1)
                    if (dev != null) recordDeviceBattery(dev, level)
                }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
                    if (dev != null) {
                        if (state == BluetoothProfile.STATE_CONNECTED) recordDeviceBattery(dev, readBatteryReflect(dev))
                        else if (state == BluetoothProfile.STATE_DISCONNECTED) audioBatteries.remove(dev.address)
                    }
                    publishBatteryStatus()
                }
            }
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.A2DP) a2dpProxy = proxy as? BluetoothA2dp
            if (profile == BluetoothProfile.HEADSET) headsetProxy = proxy as? BluetoothHeadset
            scanConnectedAudioDevices()
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) a2dpProxy = null
            if (profile == BluetoothProfile.HEADSET) headsetProxy = null
        }
    }

    private val periodicSync = object : Runnable {
        override fun run() {
            if (!status.value.running) return
            updateMediaState(forcePush = false)
            handler.postDelayed(this, SYNC_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        btAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        mediaSessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridge()
                return START_NOT_STICKY
            }
            ACTION_SYNC -> {
                if (status.value.running) {
                    scanConnectedAudioDevices()
                    refreshSessions()
                    updateMediaState(forcePush = true)
                    pushNotesNotification(this)
                }
                return START_STICKY
            }
            ACTION_CMD -> {
                if (!status.value.running) {
                    val fgNotif = buildForegroundNotification()
                    if (Build.VERSION.SDK_INT >= 29) {
                        startForeground(
                            NOTIF_ID_FG,
                            fgNotif,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                        )
                    } else {
                        startForeground(NOTIF_ID_FG, fgNotif)
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                val cmd = intent.getStringExtra(EXTRA_CMD)
                if (!cmd.isNullOrEmpty()) executeCommand(cmd)
                if (!status.value.running) stopSelf()
                return START_STICKY
            }
            else -> startBridge()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun startBridge() {
        val fgNotif = buildForegroundNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIF_ID_FG,
                fgNotif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID_FG, fgNotif)
        }

        status.value = status.value.copy(running = true, listenerEnabled = MediaBridgeNotificationListener.isEnabled(this), lastError = null)
        registerBtMonitors()
        registerMediaListener()
        handler.removeCallbacks(periodicSync)
        handler.postDelayed(periodicSync, SYNC_INTERVAL_MS)
        updateMediaState(forcePush = true)
        pushNotesNotification(this)
    }

    private fun stopBridge() {
        teardown()
        stopForeground(STOP_FOREGROUND_REMOVE)
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID_BRIDGE)
        stopSelf()
    }

    private fun teardown() {
        handler.removeCallbacks(periodicSync)
        try { mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsListener) } catch (_: Exception) {}
        bindController(null)
        if (btReceiverRegistered) {
            try { unregisterReceiver(btReceiver) } catch (_: Exception) {}
            btReceiverRegistered = false
        }
        a2dpProxy?.let { try { btAdapter?.closeProfileProxy(BluetoothProfile.A2DP, it) } catch (_: Exception) {} }
        headsetProxy?.let { try { btAdapter?.closeProfileProxy(BluetoothProfile.HEADSET, it) } catch (_: Exception) {} }
        a2dpProxy = null
        headsetProxy = null
        status.value = status.value.copy(running = false)
    }

    private fun registerBtMonitors() {
        if (!btReceiverRegistered) {
            val f = IntentFilter().apply {
                addAction(ACTION_BATTERY_LEVEL_CHANGED)
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(btReceiver, f, RECEIVER_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(btReceiver, f)
            btReceiverRegistered = true
        }
        try {
            btAdapter?.getProfileProxy(this, profileListener, BluetoothProfile.A2DP)
            btAdapter?.getProfileProxy(this, profileListener, BluetoothProfile.HEADSET)
        } catch (_: SecurityException) {
            status.value = status.value.copy(lastError = "Missing Bluetooth permission")
        }
    }

    private fun scanConnectedAudioDevices() {
        val devs = buildList {
            try { a2dpProxy?.connectedDevices?.let { addAll(it) } } catch (_: SecurityException) {}
            try { headsetProxy?.connectedDevices?.let { addAll(it) } } catch (_: SecurityException) {}
        }
        val activeAddrs = devs.map { it.address }.toSet()
        audioBatteries.keys.retainAll(activeAddrs)
        for (d in devs) {
            val prev = audioBatteries[d.address]?.second ?: -1
            val lvl = readBatteryReflect(d).takeIf { it in 0..100 } ?: prev
            recordDeviceBattery(d, lvl)
        }
        publishBatteryStatus()
    }

    private fun recordDeviceBattery(dev: BluetoothDevice, level: Int) {
        val name = try { dev.name } catch (_: SecurityException) { null } ?: dev.address
        val cleanLevel = if (level in 0..100) level else (audioBatteries[dev.address]?.second ?: -1)
        audioBatteries[dev.address] = name to cleanLevel
        publishBatteryStatus()
    }

    private fun publishBatteryStatus() {
        val best = audioBatteries.values.firstOrNull { it.second in 0..100 } ?: audioBatteries.values.firstOrNull()
        val prevBat = status.value.earbudBattery
        status.value = status.value.copy(earbudName = best?.first, earbudBattery = best?.second ?: -1)
        if (prevBat != status.value.earbudBattery && status.value.running) pushBridgeNotification(force = true)
    }

    private fun readBatteryReflect(dev: BluetoothDevice): Int = try {
        val m = dev.javaClass.getMethod("getBatteryLevel")
        (m.invoke(dev) as? Int) ?: -1
    } catch (_: Exception) {
        -1
    }

    private fun registerMediaListener() {
        val enabled = MediaBridgeNotificationListener.isEnabled(this)
        status.value = status.value.copy(listenerEnabled = enabled)
        if (!enabled) return
        val comp = MediaBridgeNotificationListener.component(this)
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
            mediaSessionManager?.addOnActiveSessionsChangedListener(sessionsListener, comp, handler)
            refreshSessions()
        } catch (e: SecurityException) {
            status.value = status.value.copy(lastError = e.message)
        }
    }

    private fun refreshSessions() {
        if (!MediaBridgeNotificationListener.isEnabled(this)) {
            status.value = status.value.copy(listenerEnabled = false)
            bindController(null)
            return
        }
        try {
            val list = mediaSessionManager?.getActiveSessions(MediaBridgeNotificationListener.component(this)).orEmpty()
            status.value = status.value.copy(listenerEnabled = true, lastError = null)
            bindController(pickController(list))
        } catch (e: SecurityException) {
            status.value = status.value.copy(listenerEnabled = false, lastError = e.message)
            bindController(null)
        }
    }

    private fun pickController(list: List<MediaController>?): MediaController? {
        if (list.isNullOrEmpty()) return null
        return list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
    }

    private fun bindController(next: MediaController?) {
        if (activeController?.sessionToken == next?.sessionToken) {
            updateMediaState(forcePush = false)
            return
        }
        try { activeController?.unregisterCallback(controllerCallback) } catch (_: Exception) {}
        activeController = next
        try { next?.registerCallback(controllerCallback, handler) } catch (_: Exception) {}
        updateMediaState(forcePush = true)
    }

    private fun computePositionMs(state: PlaybackState?, durationMs: Long): Long {
        state ?: return 0L
        var pos = state.position.coerceAtLeast(0L)
        if (state.state == PlaybackState.STATE_PLAYING && state.lastPositionUpdateTime > 0L) {
            val delta = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
            if (delta > 0L) pos += (delta * state.playbackSpeed.coerceAtLeast(0f)).toLong()
        }
        if (durationMs > 0L) pos = pos.coerceAtMost(durationMs)
        return pos
    }

    private fun updateMediaState(forcePush: Boolean) {
        val c = activeController
        val meta = c?.metadata
        val pb = c?.playbackState
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
        val durationMs = (meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
        val playing = pb?.state == PlaybackState.STATE_PLAYING
        val posMs = computePositionMs(pb, durationMs)

        val prev = status.value
        val changed = prev.playing != playing || prev.title != title || prev.artist != artist ||
            (prev.durationMs / 1000L) != (durationMs / 1000L)
        status.value = prev.copy(
            title = title,
            artist = artist,
            playing = playing,
            positionMs = posMs,
            durationMs = durationMs
        )
        if (status.value.running) pushBridgeNotification(force = forcePush || changed)
    }

    private fun executeCommand(cmd: String) {
        status.value = status.value.copy(lastCommand = cmd)
        if (handleNotesCommand(this, cmd)) return
        val c = activeController
        val controls = c?.transportControls
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when {
            cmd == "T" -> if (status.value.playing) controls?.pause() else controls?.play()
            cmd == "N" -> controls?.skipToNext()
            cmd == "P" -> controls?.skipToPrevious()
            cmd == "V+" -> adjustMediaVolume(audio, c, cmd, raise = true)
            cmd == "V-" -> adjustMediaVolume(audio, c, cmd, raise = false)
            cmd.startsWith("S:") -> {
                val sec = cmd.removePrefix("S:").toLongOrNull()
                if (sec != null && sec >= 0L) controls?.seekTo(sec * 1000L)
            }
            cmd == "R" -> scanConnectedAudioDevices()
        }
        updateMediaState(forcePush = true)
    }

    private fun activeOutputLabel(audio: AudioManager): String {
        val btConnected = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                it.type == AudioDeviceInfo.TYPE_HEARING_AID
        } || audioBatteries.isNotEmpty()
        return if (btConnected) "bt" else "speaker"
    }

    private fun adjustMediaVolume(audio: AudioManager, controller: MediaController?, cmd: String, raise: Boolean) {
        val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val step = maxOf(1, max / 15)
        val target = (if (raise) cur + step else cur - step).coerceIn(0, max)
        val dir = if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        val out = activeOutputLabel(audio)

        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
        } catch (e: Exception) {
            status.value = status.value.copy(lastError = "setStreamVolume: ${e.message}")
        }

        val afterSet = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (afterSet != target) {
            repeat(step) {
                try { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI) } catch (_: Exception) {}
            }
        } else if (out == "speaker") {
            try { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI) } catch (_: Exception) {}
        }

        if (target != cur && audio.getStreamVolume(AudioManager.STREAM_MUSIC) == cur) {
            try { VolumeProxyActivity.launch(this, raise) } catch (_: Exception) {}
            try { controller?.adjustVolume(dir, AudioManager.FLAG_SHOW_UI) } catch (_: Exception) {}
            if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == cur) {
                val key = if (raise) KeyEvent.KEYCODE_VOLUME_UP else KeyEvent.KEYCODE_VOLUME_DOWN
                try {
                    audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                    audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                } catch (_: Exception) {}
            }
        }

        val finalVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        status.value = status.value.copy(lastCommand = "$cmd [$out] cur=$cur target=$target after=$finalVol max=$max")
        Log.d("Fit3MediaBridge", "Volume $cmd [$out]: cur=$cur target=$target after=$finalVol max=$max")
    }

    private fun pushBridgeNotification(force: Boolean) {
        val st = status.value
        val (hdr, body) = formatWirePayload(st)
        val now = SystemClock.elapsedRealtime()
        if (!force && hdr == lastPostedHeader && body == lastPostedBody && (now - lastPostedAtMs) < SYNC_INTERVAL_MS) {
            return
        }
        lastPostedHeader = hdr
        lastPostedBody = body
        lastPostedAtMs = now

        val replyIntent = Intent(this, MediaReplyReceiver::class.java)
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        val replyPi = PendingIntent.getBroadcast(this, 100, replyIntent, piFlags)
        val remoteInput = RemoteInput.Builder(KEY_CMD).setLabel("Cmd").build()
        val action = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_play),
            "Cmd",
            replyPi
        ).addRemoteInput(remoteInput).build()

        val n = Notification.Builder(this, CH_BRIDGE)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle(body)
            .setContentText(hdr)
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .setSortKey("z")
            .addAction(action)
            .build()

        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID_BRIDGE, n)
    }

    private fun buildForegroundNotification(): Notification {
        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CH_FG)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.bridge_fg_title))
            .setContentText(getString(R.string.bridge_fg_text))
            .setContentIntent(openPi)
            .setOngoing(true)
            .build()
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_FG, getString(R.string.bridge_fg_channel), NotificationManager.IMPORTANCE_MIN)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_BRIDGE, getString(R.string.bridge_data_channel), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
    }

    companion object {
        const val KEY_CMD = "f3m_cmd"
        private const val CH_FG = "media_fg"
        private const val CH_BRIDGE = "media_bridge"
        private const val NOTIF_ID_FG = 1001
        private const val NOTIF_ID_BRIDGE = 1002
        const val NOTIF_ID_NOTES = 1003
        private const val SYNC_INTERVAL_MS = 10_000L

        private const val ACTION_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        private const val EXTRA_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"

        private const val ACTION_START = "dev.fit3.toolkit.bridge.START"
        private const val ACTION_STOP = "dev.fit3.toolkit.bridge.STOP"
        private const val ACTION_SYNC = "dev.fit3.toolkit.bridge.SYNC"
        private const val ACTION_CMD = "dev.fit3.toolkit.bridge.CMD"
        private const val EXTRA_CMD = "cmd"

        val status = MutableStateFlow(BridgeStatus())

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, MediaBridgeService::class.java).setAction(ACTION_START))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, MediaBridgeService::class.java).setAction(ACTION_STOP))
        }

        fun syncNow(ctx: Context) {
            if (status.value.running) ctx.startService(Intent(ctx, MediaBridgeService::class.java).setAction(ACTION_SYNC))
        }

        fun dispatchCommand(ctx: Context, cmd: String) {
            ctx.startForegroundService(Intent(ctx, MediaBridgeService::class.java).setAction(ACTION_CMD).putExtra(EXTRA_CMD, cmd))
        }

        fun refreshFromListener(ctx: Context) {
            status.value = status.value.copy(listenerEnabled = MediaBridgeNotificationListener.isEnabled(ctx))
            if (status.value.running) syncNow(ctx)
        }

        fun syncNotes(ctx: Context) {
            pushNotesNotification(ctx)
        }

        fun isNotesCommand(cmd: String): Boolean =
            cmd == "N+" || cmd == "N-" || cmd == "P+" || cmd == "P-" || cmd == "DEL" || cmd.startsWith("NEW|")

        fun handleNotesCommand(ctx: Context, cmd: String): Boolean {
            when {
                cmd == "N+" -> NotesStore.nextNote(ctx)
                cmd == "N-" -> NotesStore.prevNote(ctx)
                cmd == "P+" -> NotesStore.nextPage(ctx)
                cmd == "P-" -> NotesStore.prevPage(ctx)
                cmd == "DEL" -> NotesStore.deleteCurrent(ctx)
                cmd.startsWith("NEW|") -> NotesStore.createFromWatch(ctx, cmd.removePrefix("NEW|"))
                else -> return false
            }
            status.value = status.value.copy(lastCommand = cmd)
            pushNotesNotification(ctx)
            return true
        }

        fun pushNotesNotification(ctx: Context) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CH_BRIDGE, ctx.getString(R.string.bridge_data_channel), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
            val st = NotesStore.ensureLoaded(ctx)
            val (hdr, body) = NotesStore.formatWirePayload(st)

            val replyIntent = Intent(ctx, MediaReplyReceiver::class.java)
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val replyPi = PendingIntent.getBroadcast(ctx, 101, replyIntent, piFlags)
            val remoteInput = RemoteInput.Builder(KEY_CMD).setLabel("Cmd").build()
            val action = Notification.Action.Builder(
                Icon.createWithResource(ctx, android.R.drawable.ic_menu_edit),
                "Cmd",
                replyPi
            ).addRemoteInput(remoteInput).build()

            val n = Notification.Builder(ctx, CH_BRIDGE)
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setContentTitle(hdr)
                .setContentText(body)
                .setOnlyAlertOnce(true)
                .setOngoing(false)
                .setSortKey("zn")
                .addAction(action)
                .build()

            nm.notify(NOTIF_ID_NOTES, n)
        }

        internal fun sanitizeAscii(input: String): String {
            if (input.isEmpty()) return ""
            val normalized = Normalizer.normalize(input, Normalizer.Form.NFD)
                .replace('\u2018', '\'')
                .replace('\u2019', '\'')
                .replace('\u201C', '"')
                .replace('\u201D', '"')
                .replace('\u2013', '-')
                .replace('\u2014', '-')
            val sb = StringBuilder(normalized.length)
            for (ch in normalized) {
                if (ch.code in 0x20..0x7E) sb.append(ch)
            }
            return sb.toString().replace(Regex("\\s+"), " ").trim()
        }

        internal fun formatWirePayload(st: BridgeStatus): Pair<String, String> {
            val playFlag = if (st.playing) 1 else 0
            val posSec = (st.positionMs / 1000L).coerceAtLeast(0L)
            val durSec = (st.durationMs / 1000L).coerceAtLeast(0L)
            val bat = st.earbudBattery.coerceIn(-1, 100)
            val hdr = "F3M|$playFlag|$posSec|$durSec|$bat"
            val t = sanitizeAscii(st.title)
            val a = sanitizeAscii(st.artist)
            val rawBody = when {
                t.isNotEmpty() && a.isNotEmpty() -> "$t - $a"
                t.isNotEmpty() -> t
                else -> "No Media"
            }
            return hdr to rawBody.take(90)
        }
    }
}
