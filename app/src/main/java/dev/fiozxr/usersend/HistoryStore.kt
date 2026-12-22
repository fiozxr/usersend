package dev.fiozxr.usersend

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One browser upload recorded in the receive history. */
data class ReceivedEntry(
    val id: String,
    val name: String,
    val size: Long,
    val at: Long,
    val source: String,
    val path: String = "",
)

/** Persisted list of files received from browsers (newest first). */
class HistoryStore(context: Context) {

    private val prefs = context.getSharedPreferences("usersend_history", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(load())
    val state: StateFlow<List<ReceivedEntry>> = _state.asStateFlow()

    fun add(
        name: String,
        size: Long,
        at: Long = System.currentTimeMillis(),
        source: String = "",
        path: String = "",
    ): ReceivedEntry {
        val entry = ReceivedEntry(UUID.randomUUID().toString(), name, size, at, source, path)
        val updated = (listOf(entry) + _state.value).take(MAX_ENTRIES)
        _state.value = updated
        save(updated)
        return entry
    }

    fun remove(id: String) {
        val updated = _state.value.filterNot { it.id == id }
        _state.value = updated
        save(updated)
    }

    fun clear() {
        _state.value = emptyList()
        save(emptyList())
    }

    private fun load(): List<ReceivedEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                ReceivedEntry(
                    id = o.optString("id").ifEmpty { UUID.randomUUID().toString() },
                    name = o.optString("name").ifEmpty { return@mapNotNull null },
                    size = o.optLong("size", 0),
                    at = o.optLong("at", 0),
                    source = o.optString("source", ""),
                    path = o.optString("path", ""),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun save(entries: List<ReceivedEntry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("name", e.name)
                    .put("size", e.size)
                    .put("at", e.at)
                    .put("source", e.source)
                    .put("path", e.path),
            )
        }
        prefs.edit().putString(KEY_ENTRIES, arr.toString()).apply()
    }

    private companion object {
        const val KEY_ENTRIES = "entries"
        const val MAX_ENTRIES = 200
    }
}
