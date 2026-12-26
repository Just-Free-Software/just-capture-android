package fyi.justfreesoftware.justcapture.services

import android.media.MediaMetadataRetriever
import android.util.Log
import fyi.justfreesoftware.justcapture.data.SessionStore
import fyi.justfreesoftware.justcapture.model.VideoChunk
import fyi.justfreesoftware.justcapture.services.recording.ClipJournal
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lists finished clips the app died before recording in its session: the file
 * is complete, but nothing knows about it, so it would never upload. Runs once
 * per launch, before anything starts uploading.
 *
 * The clip that was still being written is rebuilt from its [ClipJournal] first,
 * up to the last frame that was saved.
 */
object ClipRecovery {
    private const val TAG = "ClipRecovery"
    private const val MS_PER_SECOND = 1000.0
    private val FINISHED_CLIP = Regex("""chunk_(\d+)\.mp4""")

    suspend fun recoverInterruptedClips(store: SessionStore) {
        // Listed before anything suspends, so a recording started meanwhile isn't touched.
        val saved = store.sessions.value
        val interrupted = store.interruptedSessionIds
        val withJournals = withContext(Dispatchers.IO) {
            saved.filter { journals(store.directory(it.id)).isNotEmpty() }.map { it.id }.toSet()
        }
        for (session in saved.filter { it.id in interrupted || it.id in withJournals }) {
            val listed = session.chunks.map { it.index }.toSet()
            val found = withContext(Dispatchers.IO) {
                val directory = store.directory(session.id)
                journals(directory).forEach { rebuild(it) }
                unlistedClips(directory, listed)
            }
            if (found.isNotEmpty()) {
                Log.i(TAG, "Recovered ${found.size} unlisted clip(s) in session ${session.id}")
                store.update(session.id) { current ->
                    val known = current.chunks.map { it.index }.toSet()
                    current.copy(chunks = (current.chunks + found.filter { it.index !in known }).sortedBy { it.index })
                }
            }
        }
        store.clearInterruptedSessions()
    }

    private fun journals(directory: File): List<File> =
        directory.listFiles().orEmpty().filter { ClipJournal.indexOf(it) != null }

    /** Turns a journal into its finished clip. One that fails, e.g. on a full disk, is kept for the next launch. */
    private fun rebuild(journal: File) {
        val index = ClipJournal.indexOf(journal) ?: return
        val clip = File(journal.parentFile, "chunk_$index.mp4")
        // The app can die between finishing a clip and deleting its journal.
        if (clip.exists() && durationSec(clip) != null) {
            journal.delete()
            return
        }
        val partial = File(journal.parentFile, ".chunk_$index.partial.mp4")
        runCatching {
            val rebuilt = ClipJournal.rebuild(journal, partial)
            if (rebuilt && !partial.renameTo(clip)) throw IOException("The clip couldn't be saved.")
            Log.i(TAG, if (rebuilt) "Rebuilt ${clip.name}" else "Nothing to rebuild for ${clip.name}")
            if (!rebuilt) partial.delete()
            journal.delete()
        }.onFailure {
            Log.w(TAG, "Couldn't rebuild ${clip.name}: ${it.message}")
            partial.delete()
        }
    }

    private fun unlistedClips(directory: File, listed: Set<Int>): List<VideoChunk> =
        directory.listFiles().orEmpty().mapNotNull { file ->
            val index = FINISHED_CLIP.matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull()
            val durationSec = if (index == null || index in listed) null else durationSec(file)
            if (index == null || durationSec == null) {
                null
            } else {
                VideoChunk(
                    id = UUID.randomUUID().toString(),
                    index = index,
                    localPath = file.absolutePath,
                    createdAtEpochMs = file.lastModified(),
                    durationSec = durationSec,
                    fileSizeBytes = file.length()
                )
            }
        }

    /** Null when the file isn't a playable video. */
    private fun durationSec(file: File): Double? {
        val retriever = MediaMetadataRetriever()
        // An unreadable file throws rather than reporting no duration.
        val durationMs = runCatching {
            retriever.setDataSource(file.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        }.getOrNull()
        runCatching { retriever.release() }
        return durationMs?.takeIf { it > 0 }?.let { it / MS_PER_SECOND }
    }
}
