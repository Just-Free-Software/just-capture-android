package fyi.justfreesoftware.justcapture

import android.app.Application
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Looper
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import fyi.justfreesoftware.justcapture.data.SessionStore
import fyi.justfreesoftware.justcapture.model.RecordingSession
import fyi.justfreesoftware.justcapture.services.BackgroundSyncWorker
import fyi.justfreesoftware.justcapture.services.ClipRecovery
import fyi.justfreesoftware.justcapture.services.recording.ClipJournal
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaMetadataRetriever

/** What's left behind, and picked up again, when the app or phone dies mid-recording. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class InterruptedRecordingTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val directory = File(context.cacheDir, "journal").apply { mkdirs() }

    private val video = MediaFormat.createVideoFormat("video/avc", 1920, 1080).apply {
        setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(1, 2, 3)))
        setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(4, 5)))
    }
    private val audio = MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 1)

    /** Writes [frames] video frames, each followed by an audio frame slightly ahead of it. */
    private fun writeJournal(directory: File, index: Int, frames: Int): File {
        val journal = ClipJournal.start(directory, index, ClipJournal.Header(90, video, audio))!!
        // Reused for every sample, as the encoder reuses its buffers.
        val shared = ByteBuffer.allocate(FRAME_BYTES + 8)
        for (frame in 0 until frames) {
            shared.position(8)
            shared.put(frameData(frame))
            val key = if (frame == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            val info = MediaCodec.BufferInfo()
            info.set(8, FRAME_BYTES, frame * FRAME_US, key)
            journal.add(isVideo = true, shared, info)
            info.set(8, 10, frame * FRAME_US + 1, 0)
            journal.add(isVideo = false, shared, info)
        }
        journal.close()
        val file = ClipJournal.fileFor(directory, index)
        waitUntil { samples(file).size == frames * 2 }
        return file
    }

    private fun frameData(frame: Int) = Random(frame).nextBytes(FRAME_BYTES)

    private fun samples(file: File) = buildList { ClipJournal.read(file) { add(it) } }

    private fun waitUntil(condition: () -> Boolean) {
        repeat(500) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("timed out", condition())
    }

    @Test
    fun journalKeepsEveryFrameAndTheTrackFormats() {
        val file = writeJournal(directory, 0, frames = 20)
        val header = ClipJournal.read(file) { }!!
        assertEquals(90, header.orientationHint)
        assertEquals(1920, header.video.getInteger(MediaFormat.KEY_WIDTH))
        assertEquals(ByteBuffer.wrap(byteArrayOf(4, 5)), header.video.getByteBuffer("csd-1"))
        assertEquals(48_000, header.audio!!.getInteger(MediaFormat.KEY_SAMPLE_RATE))
        val frames = samples(file).filter { it.isVideo }
        assertEquals((0 until 20).map { it * FRAME_US }, frames.map { it.ptsUs })
        assertEquals(listOf(0), frames.indices.filter { frames[it].isKeyFrame })
        frames.forEachIndexed { i, sample -> assertArrayEquals(frameData(i), sample.data) }
    }

    @Test
    fun journalCutOffAnywhereIsReadUpToTheLastWholeFrame() {
        val whole = writeJournal(directory, 0, frames = 6).readBytes()
        val torn = File(directory, "torn")
        var previous = 0
        for (length in whole.indices) {
            torn.writeBytes(whole.copyOf(length))
            val count = samples(torn).size
            assertTrue("went backwards at $length", count >= previous)
            previous = count
        }
        assertEquals(11, previous)
    }

    @Test
    fun damagedOrUnwrittenTailIsIgnored() {
        val whole = writeJournal(directory, 0, frames = 6).readBytes()
        val file = File(directory, "damaged")
        // Losing power can leave the end of a file as zeros.
        file.writeBytes(whole + ByteArray(5_000))
        assertTrue(samples(file).take(12).size == 12 && samples(file).none { it.ptsUs > 6 * FRAME_US })
        file.writeBytes(whole.copyOf().also { it[whole.size - 5] = (it[whole.size - 5] + 1).toByte() })
        assertEquals(11, samples(file).size)
        file.writeBytes(ByteArray(100))
        assertNull(ClipJournal.read(file) { })
        assertFalse(ClipJournal.rebuild(file, File(directory, "out.mp4")))
    }

    @Test
    fun discardedJournalLeavesNothing() {
        val journal = ClipJournal.start(directory, 3, ClipJournal.Header(90, video, null))!!
        journal.discard()
        waitUntil { !ClipJournal.fileFor(directory, 3).exists() }
    }

    /** The rebuilt file itself is checked on a device: MediaMuxer is only a stand-in here. */
    @Test
    fun clipBeingRecordedIsAddedToItsSessionAtNextLaunch() = runBlocking {
        // One died while recording, the other after stop while its last clip was being finished.
        val ids = listOf("recording" to true, "stopping" to false).map { (id, isActive) ->
            SessionStore(context).add(RecordingSession(id = id, startEpochMs = 0, isActive = isActive))
            id
        }
        val store = SessionStore(context)
        for (id in ids) {
            val folder = store.directory(id).apply { mkdirs() }
            writeJournal(folder, 0, frames = 30)
            ShadowMediaMetadataRetriever.addMetadata(
                File(folder, "chunk_0.mp4").path,
                MediaMetadataRetriever.METADATA_KEY_DURATION,
                "1000"
            )
        }
        ClipRecovery.recoverInterruptedClips(store)
        for (id in ids) {
            assertEquals(id, listOf("chunk_0.mp4"), store.session(id)!!.chunks.map { it.fileName })
            assertEquals(id, listOf("chunk_0.mp4"), store.directory(id).list()!!.toList())
        }
    }

    @Test
    fun eachClipPushesBackTheRunThatCoversARecording() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        fun queued() = WorkManager.getInstance(context).getWorkInfosForUniqueWork("background-sync").get()
            .filter { it.state == WorkInfo.State.ENQUEUED }
        BackgroundSyncWorker.scheduleInCaseRecordingDies(context)
        shadowOf(Looper.getMainLooper()).idle()
        val first = queued().single()
        BackgroundSyncWorker.scheduleInCaseRecordingDies(context)
        shadowOf(Looper.getMainLooper()).idle()
        val second = queued().single()
        assertTrue("not replaced", first.id != second.id)
        // Longest clip is a minute.
        assertTrue(second.initialDelayMillis > TimeUnit.SECONDS.toMillis(60))
    }

    @Test
    @Config(application = JustCaptureApplication::class)
    fun startingARecordingQueuesTheCoveringRun() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val graph = (context as JustCaptureApplication).graph
        graph.authManager.isSignedIn.value = true
        assertTrue(graph.startRecording())
        waitUntil {
            shadowOf(Looper.getMainLooper()).idle()
            WorkManager.getInstance(context).getWorkInfosForUniqueWork("background-sync").get()
                .any { it.state == WorkInfo.State.ENQUEUED && it.initialDelayMillis > 0 }
        }
        graph.cameraManager.stopRecording()
    }

    private companion object {
        const val FRAME_BYTES = 200
        const val FRAME_US = 33_333L
    }
}
