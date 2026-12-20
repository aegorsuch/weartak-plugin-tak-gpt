package com.weartak.plugin.takgpt

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local-only voice diagnostic history. Disabling collection retains existing entries;
 * [clear] removes them without changing the collection setting.
 */
class VoiceDiagnosticLog(context: Context) {
    data class Entry(
        val id: String,
        val timestamp: Long,
        val text: String,
        val outcome: String,
    )

    private data class State(val enabled: Boolean, val entries: List<Entry>)

    private val file = File(context.noBackupFilesDir, "voice-diagnostic-log.json")
    private val atomicFile = AtomicFile(file)

    fun isEnabled(): Boolean = synchronized(lock) { readState().enabled }

    fun setEnabled(enabled: Boolean) = synchronized(lock) {
        val state = readState()
        if (state.enabled != enabled) writeState(state.copy(enabled = enabled))
    }

    /** Returns an opaque ID, or null when collection is disabled. New entries have outcome "pending". */
    fun record(transcript: String): String? = synchronized(lock) {
        val state = readState()
        if (!state.enabled) return@synchronized null
        val id = UUID.randomUUID().toString()
        val text = transcript.take(MAX_TEXT_LENGTH).let {
            if (it.isNotEmpty() && Character.isHighSurrogate(it.last()) && transcript.length > it.length &&
                Character.isLowSurrogate(transcript[it.length])
            ) it.dropLast(1) else it
        }
        val entry = Entry(id, System.currentTimeMillis(), text, "pending")
        writeState(state.copy(entries = (state.entries + entry).takeLast(MAX_ENTRIES)))
        id
    }

    /** Updates an existing entry; IDs removed by eviction or clear are ignored. */
    fun updateOutcome(id: String, outcome: String) = synchronized(lock) {
        val state = readState()
        val index = state.entries.indexOfFirst { it.id == id }
        if (index >= 0) {
            val entries = state.entries.toMutableList()
            entries[index] = entries[index].copy(outcome = outcome)
            writeState(state.copy(entries = entries))
        }
    }

    /** Returns entries in insertion order, oldest first; timestamps are Unix milliseconds. */
    fun readEntries(): List<Entry> = synchronized(lock) { readState().entries.toList() }

    fun clear() = synchronized(lock) {
        val state = readState()
        if (state.entries.isNotEmpty()) writeState(state.copy(entries = emptyList()))
    }

    private fun readState(): State {
        val json = try {
            atomicFile.openRead().bufferedReader(Charsets.UTF_8).use {
                if (!Files.notExists(File("${file.path}.bak").toPath())) {
                    throw IOException("Could not recover diagnostic history.")
                }
                it.readText()
            }
        } catch (error: FileNotFoundException) {
            val backup = File("${file.path}.bak")
            if (Files.notExists(file.toPath()) && Files.notExists(backup.toPath())) {
                return State(enabled = false, entries = emptyList())
            }
            throw error
        }
        val root = JSONObject(json)
        val array = root.getJSONArray("entries")
        val entries = (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            Entry(
                item.getString("id"),
                item.getLong("timestamp"),
                item.getString("text"),
                item.getString("outcome"),
            )
        }
        return State(root.getBoolean("enabled"), entries)
    }

    private fun writeState(state: State) {
        val entries = JSONArray()
        state.entries.forEach { entry ->
            entries.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("timestamp", entry.timestamp)
                    .put("text", entry.text)
                    .put("outcome", entry.outcome),
            )
        }
        val bytes = JSONObject().put("enabled", state.enabled).put("entries", entries)
            .toString().toByteArray(Charsets.UTF_8)
        val stream = atomicFile.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
        } catch (error: Exception) {
            try {
                atomicFile.failWrite(stream)
            } catch (cleanupError: Exception) {
                error.addSuppressed(cleanupError)
            }
            throw error
        }
        atomicFile.finishWrite(stream)
        if (!Files.notExists(File("${file.path}.new").toPath()) ||
            !file.readBytes().contentEquals(bytes)
        ) {
            throw IOException("Could not commit diagnostic history.")
        }
    }

    private companion object {
        const val MAX_ENTRIES = 100
        const val MAX_TEXT_LENGTH = 2000
        val lock = Any()
    }
}
