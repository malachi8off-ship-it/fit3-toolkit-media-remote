package dev.fit3.toolkit

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.UUID

data class Note(
    val id: String,
    val title: String,
    val body: String,
    val updatedAt: Long = System.currentTimeMillis()
)

data class NotesState(
    val notes: List<Note> = emptyList(),
    val currentIndex: Int = 0,
    val currentPage: Int = 0
)

/**
 * Local JSON-backed note store (SharedPreferences) and pagination/wire formatting for the
 * F3N watch notification bridge.
 */
object NotesStore {
    private const val PREFS = "fit3_notes"
    private const val KEY_NOTES = "notes_json"
    private const val KEY_INDEX = "current_index"
    private const val KEY_PAGE = "current_page"
    const val CHUNK_SIZE = 240

    val state = MutableStateFlow(NotesState())
    @Volatile private var loaded = false

    @Synchronized
    fun ensureLoaded(ctx: Context): NotesState {
        if (loaded) return state.value
        val sp = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = sp.getString(KEY_NOTES, null)
        val list = mutableListOf<Note>()
        if (!raw.isNullOrEmpty()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    list.add(
                        Note(
                            id = o.optString("id", UUID.randomUUID().toString()),
                            title = o.optString("title", ""),
                            body = o.optString("body", ""),
                            updatedAt = o.optLong("updatedAt", 0L)
                        )
                    )
                }
            } catch (_: Exception) {}
        }
        val idx = sp.getInt(KEY_INDEX, 0)
        val pg = sp.getInt(KEY_PAGE, 0)
        loaded = true
        return commit(ctx, list, idx, pg, persist = false)
    }

    private fun commit(ctx: Context, list: List<Note>, rawIdx: Int, rawPage: Int, persist: Boolean = true): NotesState {
        val idx = if (list.isEmpty()) 0 else rawIdx.coerceIn(0, list.lastIndex)
        val pages = if (list.isEmpty()) 1 else paginate(sanitizeBody(list[idx].body)).size
        val pg = if (list.isEmpty()) 0 else rawPage.coerceIn(0, pages - 1)
        val next = NotesState(notes = list, currentIndex = idx, currentPage = pg)
        state.value = next
        if (persist) {
            val arr = JSONArray()
            for (n in list) {
                arr.put(
                    JSONObject()
                        .put("id", n.id)
                        .put("title", n.title)
                        .put("body", n.body)
                        .put("updatedAt", n.updatedAt)
                )
            }
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_NOTES, arr.toString())
                .putInt(KEY_INDEX, idx)
                .putInt(KEY_PAGE, pg)
                .apply()
        }
        return next
    }

    @Synchronized
    fun create(ctx: Context, title: String, body: String): NotesState {
        val cur = ensureLoaded(ctx)
        val cleanTitle = title.trim().ifEmpty { deriveTitle(body) }
        val note = Note(id = UUID.randomUUID().toString(), title = cleanTitle, body = body.trim())
        val next = listOf(note) + cur.notes
        return commit(ctx, next, 0, 0).also { MediaBridgeService.syncNotes(ctx) }
    }

    @Synchronized
    fun createFromWatch(ctx: Context, rawText: String): NotesState {
        val cur = ensureLoaded(ctx)
        val clean = rawText.replace("\r\n", "\n").trim()
        if (clean.isEmpty()) return cur
        val title = deriveTitle(clean)
        val note = Note(id = UUID.randomUUID().toString(), title = title, body = clean)
        val next = listOf(note) + cur.notes
        return commit(ctx, next, 0, 0)
    }

    @Synchronized
    fun update(ctx: Context, id: String, title: String, body: String): NotesState {
        val cur = ensureLoaded(ctx)
        val cleanTitle = title.trim().ifEmpty { deriveTitle(body) }
        val next = cur.notes.map {
            if (it.id == id) it.copy(title = cleanTitle, body = body.trim(), updatedAt = System.currentTimeMillis()) else it
        }
        return commit(ctx, next, cur.currentIndex, cur.currentPage).also { MediaBridgeService.syncNotes(ctx) }
    }

    @Synchronized
    fun delete(ctx: Context, id: String): NotesState {
        val cur = ensureLoaded(ctx)
        val removedIdx = cur.notes.indexOfFirst { it.id == id }
        val next = cur.notes.filterNot { it.id == id }
        val nextIdx = if (removedIdx in 0 until cur.currentIndex) cur.currentIndex - 1 else cur.currentIndex
        return commit(ctx, next, nextIdx, 0).also { MediaBridgeService.syncNotes(ctx) }
    }

    @Synchronized
    fun deleteCurrent(ctx: Context): NotesState {
        val cur = ensureLoaded(ctx)
        if (cur.notes.isEmpty()) return cur
        val next = cur.notes.toMutableList().apply { removeAt(cur.currentIndex) }
        return commit(ctx, next, cur.currentIndex, 0)
    }

    @Synchronized
    fun move(ctx: Context, fromIndex: Int, toIndex: Int): NotesState {
        val cur = ensureLoaded(ctx)
        if (fromIndex !in cur.notes.indices || toIndex !in cur.notes.indices || fromIndex == toIndex) return cur
        val next = cur.notes.toMutableList()
        val item = next.removeAt(fromIndex)
        next.add(toIndex, item)
        val newCurIdx = when (cur.currentIndex) {
            fromIndex -> toIndex
            in (minOf(fromIndex, toIndex)..maxOf(fromIndex, toIndex)) ->
                if (fromIndex < toIndex) cur.currentIndex - 1 else cur.currentIndex + 1
            else -> cur.currentIndex
        }
        return commit(ctx, next, newCurIdx, cur.currentPage).also { MediaBridgeService.syncNotes(ctx) }
    }

    @Synchronized
    fun select(ctx: Context, index: Int, page: Int = 0): NotesState {
        val cur = ensureLoaded(ctx)
        return commit(ctx, cur.notes, index, page).also { MediaBridgeService.syncNotes(ctx) }
    }

    @Synchronized
    fun nextNote(ctx: Context): NotesState {
        val cur = ensureLoaded(ctx)
        if (cur.notes.isEmpty()) return cur
        val nextIdx = (cur.currentIndex + 1) % cur.notes.size
        return commit(ctx, cur.notes, nextIdx, 0)
    }

    @Synchronized
    fun prevNote(ctx: Context): NotesState {
        val cur = ensureLoaded(ctx)
        if (cur.notes.isEmpty()) return cur
        val prevIdx = (cur.currentIndex - 1 + cur.notes.size) % cur.notes.size
        return commit(ctx, cur.notes, prevIdx, 0)
    }

    @Synchronized
    fun nextPage(ctx: Context): NotesState {
        val cur = ensureLoaded(ctx)
        if (cur.notes.isEmpty()) return cur
        val pages = paginate(sanitizeBody(cur.notes[cur.currentIndex].body)).size
        val nextPg = if (cur.currentPage + 1 < pages) cur.currentPage + 1 else 0
        return commit(ctx, cur.notes, cur.currentIndex, nextPg)
    }

    @Synchronized
    fun prevPage(ctx: Context): NotesState {
        val cur = ensureLoaded(ctx)
        if (cur.notes.isEmpty()) return cur
        val pages = paginate(sanitizeBody(cur.notes[cur.currentIndex].body)).size
        val prevPg = if (cur.currentPage > 0) cur.currentPage - 1 else (pages - 1).coerceAtLeast(0)
        return commit(ctx, cur.notes, cur.currentIndex, prevPg)
    }

    internal fun deriveTitle(body: String): String {
        val firstLine = body.replace("\r\n", "\n").lineSequence().firstOrNull()?.trim().orEmpty()
        if (firstLine.isEmpty()) return "Watch Note"
        return if (firstLine.length <= 24) firstLine else firstLine.take(24).trimEnd()
    }

    private fun sanitizeTitle(input: String): String {
        return MediaBridgeService.sanitizeAscii(input).replace('|', '/').take(40).trim()
    }

    internal fun sanitizeBody(input: String): String {
        if (input.isEmpty()) return ""
        val normalized = Normalizer.normalize(input, Normalizer.Form.NFD)
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace('\u2018', '\'')
            .replace('\u2019', '\'')
            .replace('\u201C', '"')
            .replace('\u201D', '"')
            .replace('\u2013', '-')
            .replace('\u2014', '-')
        val sb = StringBuilder(normalized.length)
        for (ch in normalized) {
            if (ch == '\n' || ch.code in 0x20..0x7E) sb.append(ch)
        }
        return sb.toString().trim()
    }

    internal fun paginate(body: String, maxChars: Int = CHUNK_SIZE): List<String> {
        if (body.isEmpty()) return listOf("")
        val chunks = mutableListOf<String>()
        var pos = 0
        while (pos < body.length) {
            val remaining = body.length - pos
            if (remaining <= maxChars) {
                chunks.add(body.substring(pos).trim())
                break
            }
            val limit = pos + maxChars
            var split = -1
            for (i in limit downTo (pos + maxChars / 2)) {
                val c = body[i]
                if (c == '\n' || c == ' ') {
                    split = i
                    break
                }
            }
            if (split > pos) {
                chunks.add(body.substring(pos, split).trimEnd())
                pos = split + 1
                while (pos < body.length && body[pos] == ' ') pos++
            } else {
                chunks.add(body.substring(pos, limit))
                pos = limit
            }
        }
        return chunks.filter { it.isNotEmpty() }.ifEmpty { listOf("") }
    }

    fun formatWirePayload(st: NotesState): Pair<String, String> {
        if (st.notes.isEmpty()) {
            return "F3N|0|0|0/0|No Notes" to "Tap + New on watch or add a note on phone."
        }
        val idx = st.currentIndex.coerceIn(0, st.notes.lastIndex)
        val note = st.notes[idx]
        val pages = paginate(sanitizeBody(note.body))
        val pg = st.currentPage.coerceIn(0, pages.lastIndex)
        val title = sanitizeTitle(note.title).ifEmpty { "Untitled" }
        val hdr = "F3N|${idx + 1}|${st.notes.size}|${pg + 1}/${pages.size}|$title"
        val body = pages[pg].ifEmpty { "(Empty)" }
        return hdr to body
    }
}

@Composable
fun Notes() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { NotesStore.ensureLoaded(ctx) }
    val st by NotesStore.state.collectAsState()

    var editingNote by remember { mutableStateOf<Note?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deletingNote by remember { mutableStateOf<Note?>(null) }

    Heading(stringResource(R.string.notes_heading)) {
        TextButton({ MediaBridgeService.syncNotes(ctx) }, Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.notes_sync))
        }
    }

    PrimaryButton({ creating = true }) { Text(stringResource(R.string.notes_new)) }

    if (st.notes.isEmpty()) {
        Notice(Tone.Info, stringResource(R.string.notes_empty_title)) {
            Text(stringResource(R.string.notes_empty_body), style = MaterialTheme.typography.bodySmall)
        }
    } else {
        val currentNote = st.notes.getOrNull(st.currentIndex)
        if (currentNote != null) {
            val pages = NotesStore.paginate(NotesStore.sanitizeBody(currentNote.body))
            Notice(
                Tone.Good,
                stringResource(R.string.notes_active_title, st.currentIndex + 1, st.notes.size, currentNote.title.ifEmpty { "Untitled" })
            ) {
                Text(
                    stringResource(R.string.notes_active_pages, st.currentPage + 1, pages.size),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        st.notes.forEachIndexed { idx, note ->
            val selected = idx == st.currentIndex
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer
                )
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "${idx + 1}. ${note.title.ifEmpty { "Untitled" }}",
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                note.body.ifEmpty { "(Empty)" },
                                style = MaterialTheme.typography.bodySmall,
                                color = muted,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!selected) {
                            FilledTonalButton({ NotesStore.select(ctx, idx, 0) }) {
                                Text(stringResource(R.string.notes_show))
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton({ NotesStore.move(ctx, idx, idx - 1) }, enabled = idx > 0) {
                            Text(stringResource(R.string.notes_up))
                        }
                        OutlinedButton({ NotesStore.move(ctx, idx, idx + 1) }, enabled = idx < st.notes.lastIndex) {
                            Text(stringResource(R.string.notes_down))
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton({ editingNote = note }) { Text(stringResource(R.string.notes_edit)) }
                        TextButton(
                            { deletingNote = note },
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                        ) {
                            Text(stringResource(R.string.remove))
                        }
                    }
                }
            }
        }
    }

    if (creating || editingNote != null) {
        val target = editingNote
        var title by remember(target) { mutableStateOf(target?.title ?: "") }
        var body by remember(target) { mutableStateOf(target?.body ?: "") }
        AlertDialog(
            onDismissRequest = { creating = false; editingNote = null },
            title = { Text(stringResource(if (target == null) R.string.notes_new else R.string.notes_edit_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text(stringResource(R.string.notes_field_title)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = body,
                        onValueChange = { body = it },
                        label = { Text(stringResource(R.string.notes_field_body)) },
                        minLines = 4,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (target == null) NotesStore.create(ctx, title, body)
                        else NotesStore.update(ctx, target.id, title, body)
                        creating = false
                        editingNote = null
                    },
                    enabled = title.isNotBlank() || body.isNotBlank()
                ) { Text(stringResource(R.string.notes_save)) }
            },
            dismissButton = {
                TextButton({ creating = false; editingNote = null }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    deletingNote?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingNote = null },
            title = { Text(stringResource(R.string.notes_delete_title)) },
            text = { Text(stringResource(R.string.notes_delete_body, target.title.ifEmpty { "Untitled" })) },
            confirmButton = {
                TextButton({
                    NotesStore.delete(ctx, target.id)
                    deletingNote = null
                }) { Text(stringResource(R.string.remove)) }
            },
            dismissButton = {
                TextButton({ deletingNote = null }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }
}
