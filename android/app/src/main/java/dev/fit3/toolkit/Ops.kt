package dev.fit3.toolkit

import android.content.Context
import android.bluetooth.BluetoothManager
import androidx.annotation.StringRes
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** what the phone knows about the stock package the user supplied */
data class StockInfo(val size: Long, val sha256: String, val known: Boolean, val ok: Boolean, val why: String)
/** the loaders carried in the APK (assets/manifest.json) */
data class Language(val id: String, val name: String, val layout: String)
data class Variant(val id: String, val label: String, val size: Int, val freeUsed: Int, val free: Int, val languages: List<Language>)
data class BundledApp(val asset: String, val name: String, @StringRes val description: Int)          // description: a string resource, 0 for none
data class Manifest(val variants: List<Variant>) { fun variant(id: String) = variants.first { it.id == id } }

/** what an operation is, for the status card and the Apps screen; the label is a string resource, so it is translated */
enum class OpKind(@StringRes val label: Int) {
    ListApps(R.string.op_list_apps), Install(R.string.op_install), Update(R.string.op_update), Remove(R.string.op_remove), Flash(R.string.op_flash), Upload(R.string.op_upload), Pull(R.string.op_pull),
    CheckStock(R.string.op_check_stock), BuildPackage(R.string.op_build), DownloadStock(R.string.op_download), CopyStock(R.string.op_copy_stock)
}
/** where the last operation stands: the screens react to this, never to the wording of a message */
sealed interface OpState {
    object Idle : OpState
    data class Running(val kind: OpKind, val subject: String? = null) : OpState          // subject: what it works on, e.g. the name of the app
    data class Done(val kind: OpKind) : OpState
    data class Failed(val kind: OpKind, val message: String, val subject: String? = null) : OpState
}

/** What Python reports to: log lines and progress. Public methods because Python calls them by name. */
class Sink {
    fun line(m: String) { Ops.log.value = (Ops.log.value + m).takeLast(2000) }
    fun progress(label: String, done: Long, total: Long) { Ops.progress.value = Triple(label, done, total) }
}

/** Every operation of the app is a call into f3_android.py (the toolkit's own library code); this is the only place that knows the module's names. */
object Ops {
    val log = MutableStateFlow<List<String>>(emptyList())
    val progress = MutableStateFlow<Triple<String, Long, Long>?>(null)
    val busy = MutableStateFlow(false)
    val slots = MutableStateFlow<List<String>>(emptyList())
    val state = MutableStateFlow<OpState>(OpState.Idle)
    val stock = MutableStateFlow<StockInfo?>(null)
    val built = MutableStateFlow<String?>(null)          // sha256 of the package built on this phone (filesDir/package.bin), null when there is none
    @Volatile var pending: (() -> Unit)? = null     // set by the UI, run once by OpService (a foreground service, so the system keeps the process alive)
    private val sink = Sink()

    private fun mod(ctx: Context): PyObject {
        if (!Python.isStarted()) Python.start(AndroidPlatform(ctx.applicationContext))
        return Python.getInstance().getModule("f3_android")
    }
    private fun logDir(ctx: Context) = ctx.getExternalFilesDir("logs")!!.apply { mkdirs() }.absolutePath
    private fun adapter(ctx: Context): BtAdapter {
        val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        return BtAdapter(bm.adapter ?: throw IllegalStateException(ctx.getString(R.string.err_no_bluetooth)))
    }

    /** runs `fn` and turns any failure (Python's f3_link.Error included) into a Failed state */
    fun guard(kind: OpKind, subject: String? = null, fn: () -> Unit) {
        busy.value = true; progress.value = null; state.value = OpState.Running(kind, subject)
        try { fn(); state.value = OpState.Done(kind) } catch (e: Exception) { sink.line("ERROR: ${e.message}"); state.value = OpState.Failed(kind, e.message?.lineSequence()?.firstOrNull()?.take(300) ?: "", subject) } finally { busy.value = false }
    }

    fun listSlots(ctx: Context, addr: String) = guard(OpKind.ListApps) { slots.value = mod(ctx).callAttr("list_slots", addr, adapter(ctx), sink, logDir(ctx)).asList().map { it.toString() } }
    /** `update`: an app of this name is already on the watch and its slot is rewritten (the library picks that slot itself); only the wording of the status differs */
    fun install(ctx: Context, addr: String, data: ByteArray, label: String, slot: Int, force: Boolean, update: Boolean = false) =
        guard(if (update) OpKind.Update else OpKind.Install, label) { mod(ctx).callAttr("install", addr, adapter(ctx), data, label, slot, force, sink, logDir(ctx)); listSlots(ctx, addr) }
    fun remove(ctx: Context, addr: String, slot: Int, name: String? = null) = guard(OpKind.Remove, name) { mod(ctx).callAttr("remove", addr, adapter(ctx), slot, sink, logDir(ctx)); listSlots(ctx, addr) }
    fun flash(ctx: Context, addr: String, path: String, verify: Boolean, start: Boolean) =
        guard(if (start) OpKind.Flash else OpKind.Upload) { mod(ctx).callAttr("flash", addr, adapter(ctx), path, verify, start, sink, logDir(ctx)) }
    fun pull(ctx: Context, addr: String, paths: List<String>) =
        guard(OpKind.Pull) {
            val r = mod(ctx).callAttr("pull", addr, adapter(ctx), paths, ctx.getExternalFilesDir("pulled")!!.apply { mkdirs() }.absolutePath, sink, logDir(ctx)).asMap()
            val bad = r.filter { it.value == null }.keys.map { it.toString() }       // pull() reports a file it could not read in the log and goes on: the status must not say "done" then
            if (bad.isNotEmpty()) throw IllegalStateException(ctx.getString(R.string.err_pull, bad.joinToString(", ")))
        }

    /** (name, image bytes, relocations) or throws with the reason the file is not an app for this firmware */
    fun checkF3x(ctx: Context, data: ByteArray): Triple<String, Int, Int> =
        mod(ctx).callAttr("check_f3x", data).asList().let { Triple(it[0].toString(), it[1].toInt(), it[2].toInt()) }
    fun checkPackage(ctx: Context, path: String): String = mod(ctx).callAttr("check_package", path).toString()

    // ---- the setup wizard: the stock package is the user's, the loaders are ours (assets), the patching runs here in Python
    fun stockFile(ctx: Context) = File(ctx.filesDir, "stock.bin")
    fun packageFile(ctx: Context) = File(ctx.filesDir, "package.bin")
    /** the loaders this APK carries, or null when it was built with -PskipVariants */
    fun manifest(ctx: Context): Manifest? = try {
        val a = JSONObject(ctx.assets.open("manifest.json").bufferedReader().readText()).getJSONArray("variants")
        Manifest((0 until a.length()).map { a.getJSONObject(it).let { v ->
            val l = v.optJSONArray("languages")
            Variant(v.getString("id"), v.getString("label"), v.getInt("size"), v.getInt("free_used"), v.getInt("free"), if (l == null) emptyList() else (0 until l.length()).map { i -> l.getJSONObject(i).let { Language(it.getString("id"), it.getString("name"), it.getString("layout")) } }) } })
    } catch (_: Exception) { null }
    /** the example apps carried in the APK */
    fun bundledApps(ctx: Context): List<BundledApp> = try {
        val info = mapOf("tennis" to ("Tennis Score" to R.string.app_tennis), "counter" to ("Counter" to R.string.app_counter), "dice" to ("Dice" to R.string.app_dice), "mars" to ("Mars Production" to R.string.app_mars), "music_remote" to ("Media Remote" to R.string.app_music_remote), "notes" to ("Notes" to R.string.app_notes))
        (ctx.assets.list("apps") ?: emptyArray()).sorted().map { f -> val (n, d) = info[f.removeSuffix(".f3x")] ?: (f to 0); BundledApp("apps/$f", n, d) }
    } catch (_: Exception) { emptyList() }
    fun readAsset(ctx: Context, path: String): ByteArray = ctx.assets.open(path).use { it.readBytes() }

    fun refreshStock(ctx: Context) = guard(OpKind.CheckStock) { refreshStockNow(ctx) }
    fun buildPackage(ctx: Context, variantId: String, bluetoothPatches: Boolean, languages: List<String>?) = guard(OpKind.BuildPackage) {
        built.value = null; packageFile(ctx).delete()
        val sha = mod(ctx).callAttr("build_package", stockFile(ctx).path, readAsset(ctx, "loader-$variantId.bin"), readAsset(ctx, "icon.bin"), ctx.assets.open("manifest.json").bufferedReader().readText(),
            variantId, bluetoothPatches, packageFile(ctx).path, sink, languages?.toTypedArray()).toString()
        built.value = sha
    }
    /** the optional "Download" of the stock package from a third party's repository (the user agreed in a dialog); the SHA-256 is checked afterwards like for any other file */
    const val STOCK_URL = "https://github.com/yuriyurin/fit3-flasher/raw/refs/heads/main/firmware/stock-aza3.bin"
    fun downloadStock(ctx: Context) = guard(OpKind.DownloadStock) {
        val tmp = File(ctx.filesDir, "stock.part"); val c = URL(STOCK_URL).openConnection() as HttpURLConnection; c.connectTimeout = 20000; c.readTimeout = 30000
        if (c.responseCode != 200) throw IllegalStateException(ctx.getString(R.string.err_server, c.responseCode))
        val total = c.contentLengthLong; var n = 0L
        c.inputStream.use { i -> tmp.outputStream().use { o -> val b = ByteArray(1 shl 16); while (true) { val k = i.read(b); if (k < 0) break; o.write(b, 0, k); n += k; progress.value = Triple("download", n, total) } } }
        tmp.renameTo(stockFile(ctx)); sink.line("downloaded $n bytes"); refreshStockNow(ctx)
    }
    fun refreshStockNow(ctx: Context) {
        if (!stockFile(ctx).exists()) { stock.value = null; return }
        val r = mod(ctx).callAttr("stock_info", stockFile(ctx).path).asMap().mapKeys { it.key.toString() }
        stock.value = StockInfo(r["size"]!!.toLong(), r["sha256"].toString(), r["known"]!!.toBoolean(), r["ok"]!!.toBoolean(), r["why"].toString())
    }
}
