package fyi.justfreesoftware.justcapture.data

import android.content.Context
import android.util.Log
import fyi.justfreesoftware.justcapture.model.RecordingSession
import fyi.justfreesoftware.justcapture.model.VideoChunk
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persistent store for recording sessions, persisted as sessions.json in the
 * app's private storage (mirrors the iOS app's documents/sessions.json).
 *
 * All mutations happen on a single-threaded store context so state updates and
 * file writes are serialized. The UI observes [sessions] as an immutable list;
 * mutations produce updated copies.
 */
class SessionStore(context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val filesDir: File = context.filesDir
    private val storageFile = File(context.filesDir, "sessions.json")

    /** Same contents, written second, so one of the two is always whole. */
    private val backupFile = File(context.filesDir, "sessions.backup.json")
    private val storeContext = Dispatchers.IO.limitedParallelism(1)

    private val _sessions = MutableStateFlow<List<RecordingSession>>(emptyList())
    val sessions: StateFlow<List<RecordingSession>> = _sessions.asStateFlow()

    /**
     * Sessions still marked as recording when they were loaded, meaning the
     * app died mid-recording, or every session if the list had to come from
     * the backup. They may have clips that were never listed.
     */
    var interruptedSessionIds: Set<String> = emptySet()
        private set

    fun clearInterruptedSessions() {
        interruptedSessionIds = emptySet()
    }

    val currentSession: RecordingSession?
        get() = _sessions.value.firstOrNull { it.isActive } ?: _sessions.value.firstOrNull()

    init {
        // One small JSON file at app start; blocking load keeps launch ordering simple.
        runBlocking { load() }
    }

    /** Where a session's chunks live, whether or not it exists yet. */
    fun directory(sessionId: String): File = File(filesDir, "recordings/$sessionId")

    fun session(id: String): RecordingSession? = _sessions.value.firstOrNull { it.id == id }

    suspend fun add(session: RecordingSession) {
        withContext(storeContext) {
            _sessions.update { listOf(session) + it }
            persist()
        }
    }

    suspend fun appendChunk(sessionId: String, chunk: VideoChunk) {
        update(sessionId) { session ->
            session.copy(chunks = session.chunks + chunk)
        }
    }

    suspend fun update(sessionId: String, transform: (RecordingSession) -> RecordingSession) {
        withContext(storeContext) {
            _sessions.update { list -> list.map { if (it.id == sessionId) transform(it) else it } }
            persist()
        }
    }

    suspend fun updateChunk(sessionId: String, chunkId: String, transform: (VideoChunk) -> VideoChunk) {
        update(sessionId) { session ->
            session.copy(chunks = session.chunks.map { if (it.id == chunkId) transform(it) else it })
        }
    }

    /**
     * Updates a chunk without writing to disk, for frequent transient state
     * like upload progress. The next persisted change saves it along with
     * everything else.
     */
    fun updateChunkInMemory(sessionId: String, chunkId: String, transform: (VideoChunk) -> VideoChunk) {
        _sessions.update { list ->
            list.map { session ->
                if (session.id != sessionId) {
                    session
                } else {
                    session.copy(chunks = session.chunks.map { if (it.id == chunkId) transform(it) else it })
                }
            }
        }
    }

    /**
     * Marks the active session inactive (used when a recording stops). Returns
     * the session that was finalized, or null if there was no active session.
     */
    suspend fun finalizeActive(): RecordingSession? {
        var finalized: RecordingSession? = null
        withContext(storeContext) {
            _sessions.update { list ->
                list.map { session ->
                    if (session.isActive) {
                        session.copy(isActive = false).also { finalized = it }
                    } else {
                        session
                    }
                }
            }
            if (finalized != null) persist()
        }
        return finalized
    }

    /**
     * Removes a session from disk: deletes its local recording directory and
     * drops it from the in-memory list. Callers are responsible for cancelling
     * any in-flight uploads and removing related email jobs before calling
     * this so nothing races back in and re-creates state.
     */
    suspend fun delete(sessionId: String) {
        withContext(storeContext) {
            directory(sessionId).deleteRecursively()
            _sessions.update { list -> list.filterNot { it.id == sessionId } }
            persist()
        }
    }

    suspend fun save() {
        withContext(storeContext) { persist() }
    }

    private suspend fun load() {
        withContext(storeContext) {
            val saved = read(storageFile)
            val decoded = saved ?: read(backupFile) ?: return@withContext
            // Any session flagged active on disk was interrupted by a kill/relaunch;
            // finalize it so it stops appearing as "in progress".
            val hadActive = decoded.any { it.isActive }
            interruptedSessionIds = decoded.filter { it.isActive || saved == null }.map { it.id }.toSet()
            _sessions.value = decoded.map { if (it.isActive) it.copy(isActive = false) else it }
            if (hadActive || saved == null) persist()
        }
    }

    /** Null if there's no such file or it can't be read. An unreadable one is copied, since the next save replaces it. */
    private fun read(file: File): List<RecordingSession>? {
        if (!file.exists()) return null
        return try {
            json.decodeFromString<List<RecordingSession>>(file.readText())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read ${file.name}", e)
            val copy = File(filesDir, "${file.nameWithoutExtension}.unreadable.json")
            runCatching { file.copyTo(copy, overwrite = true) }
            null
        }
    }

    private fun persist() {
        try {
            val text = json.encodeToString(_sessions.value)
            write(text, storageFile)
            write(text, backupFile)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save sessions", e)
        }
    }

    /**
     * Writes then renames, so a kill mid-write can't leave a torn file. Synced
     * first, or losing power could still leave the renamed file empty.
     */
    private fun write(text: String, file: File) {
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
        tmp.renameTo(file)
    }

    private companion object {
        const val TAG = "SessionStore"
    }
}
