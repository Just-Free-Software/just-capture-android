package fyi.justfreesoftware.justcapture.services.recording

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.zip.CRC32

/**
 * A running copy of the clip being recorded, kept so the clip survives the app
 * or phone dying. [MediaMuxer] only writes an MP4's index when it finishes, so
 * the file it leaves behind can't be played. This one can be read up to its
 * last whole frame, and [rebuild] turns it into a normal clip.
 *
 * It's deleted as soon as its clip is finished. Writing happens on its own
 * thread, and a failure only ends the journal, never the recording.
 */
class ClipJournal private constructor(private val file: File) {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "ClipJournal") }

    // Only touched on the executor.
    private var output: FileOutputStream? = null
    private var lastSyncNs = System.nanoTime()

    /** Copies the sample, so the caller can reuse [buffer] straight away. */
    fun add(isVideo: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        val data = ByteArray(info.size)
        buffer.duplicate().apply {
            position(info.offset)
            get(data)
        }
        val type = if (isVideo) TYPE_VIDEO else TYPE_AUDIO
        val ptsUs = info.presentationTimeUs
        val flags = info.flags
        executor.execute { append(encode(type, ptsUs, flags, data)) }
    }

    /** The clip is safely saved, so this isn't needed. */
    fun discard() = finish { file.delete() }

    /** Leaves the file for [rebuild] at the next launch. */
    fun close() = finish { }

    private fun finish(then: () -> Unit) {
        executor.execute {
            runCatching { output?.close() }
            output = null
            then()
        }
        executor.shutdown()
    }

    private fun append(record: ByteArray) {
        val out = output ?: return
        try {
            out.write(record)
            // Written data survives the app dying; only synced data survives the phone losing power.
            if (System.nanoTime() - lastSyncNs >= SYNC_INTERVAL_NS) {
                out.fd.sync()
                lastSyncNs = System.nanoTime()
            }
        } catch (e: IOException) {
            // Usually a full disk. Give the space back to the clip itself.
            Log.w(TAG, "Stopped journaling ${file.name}: ${e.message}")
            runCatching { out.close() }
            output = null
            file.delete()
        }
    }

    class Sample(val isVideo: Boolean, val ptsUs: Long, val flags: Int, val data: ByteArray) {
        val isKeyFrame: Boolean
            get() = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
    }

    class Header(val orientationHint: Int, val video: MediaFormat, val audio: MediaFormat?)

    private class Record(val type: Int, val ptsUs: Long, val flags: Int, val data: ByteArray)

    companion object {
        private const val TAG = "ClipJournal"
        private const val TYPE_HEADER = 1
        private const val TYPE_VIDEO = 2
        private const val TYPE_AUDIO = 3
        private const val SYNC_INTERVAL_NS = 1_000_000_000L
        private const val MAX_RECORD_BYTES = 16 * 1024 * 1024
        private val JOURNAL_NAME = Regex("""\.chunk_(\d+)\.journal""")

        fun fileFor(directory: File, index: Int) = File(directory, ".chunk_$index.journal")

        /** The clip number a journal is for, or null if [file] isn't one. */
        fun indexOf(file: File): Int? = JOURNAL_NAME.matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull()

        /** Null if it can't be created; the recording goes on without one. */
        fun start(directory: File, index: Int, header: Header): ClipJournal? {
            val file = fileFor(directory, index)
            return try {
                val record = encode(TYPE_HEADER, 0, header.orientationHint, TrackFormats.encode(header))
                val output = FileOutputStream(file)
                ClipJournal(file).also { journal ->
                    journal.executor.execute {
                        journal.output = output
                        journal.append(record)
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "Recording clip ${index + 1} without a journal: ${e.message}")
                null
            }
        }

        /**
         * Writes the journal's clip to [destination] as a normal MP4. Returns
         * false if it holds no complete frame. Throws if the clip can't be written.
         */
        fun rebuild(journal: File, destination: File): Boolean {
            var lastVideoUs = -1L
            val header = read(journal) { if (it.isVideo) lastVideoUs = it.ptsUs } ?: return false
            if (lastVideoUs < 0) return false
            val muxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val videoTrack = muxer.addTrack(header.video)
                val audioTrack = header.audio?.let { muxer.addTrack(it) }
                muxer.setOrientationHint(header.orientationHint)
                muxer.start()
                val info = MediaCodec.BufferInfo()
                read(journal) { sample ->
                    val track = if (sample.isVideo) videoTrack else audioTrack
                    // Audio arrives ahead of video, so there's some with no picture to go with it.
                    if (track != null && sample.ptsUs <= lastVideoUs) {
                        info.set(0, sample.data.size, sample.ptsUs, sample.flags)
                        muxer.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
                    }
                }
                muxer.stop()
            } finally {
                muxer.release()
            }
            return true
        }

        /**
         * Passes each sample to [onSample] in order, stopping at the first one
         * that's cut short or damaged. Null if the header itself is.
         */
        fun read(journal: File, onSample: (Sample) -> Unit): Header? =
            DataInputStream(BufferedInputStream(journal.inputStream())).use { input ->
                val first = next(input)?.takeIf { it.type == TYPE_HEADER } ?: return null
                val header = TrackFormats.decode(first.flags, first.data)
                while (true) {
                    val record = next(input) ?: break
                    onSample(Sample(record.type == TYPE_VIDEO, record.ptsUs, record.flags, record.data))
                }
                header
            }

        /** One record: data length, checksum, then type, time, flags and data, which the checksum covers. */
        private fun encode(type: Int, ptsUs: Long, flags: Int, data: ByteArray): ByteArray {
            val body = ByteBuffer.allocate(BODY_HEADER_BYTES + data.size)
                .put(type.toByte()).putLong(ptsUs).putInt(flags).put(data).array()
            return ByteBuffer.allocate(Int.SIZE_BYTES * 2 + body.size)
                .putInt(data.size).putInt(checksum(body)).put(body).array()
        }

        private fun next(input: DataInputStream): Record? = try {
            val size = input.readInt()
            val expected = input.readInt()
            if (size !in 0..MAX_RECORD_BYTES) {
                null
            } else {
                val bytes = ByteArray(BODY_HEADER_BYTES + size).also { input.readFully(it) }
                val body = ByteBuffer.wrap(bytes)
                if (checksum(bytes) != expected) {
                    null
                } else {
                    Record(body.get().toInt(), body.getLong(), body.getInt(), ByteArray(size).also { body.get(it) })
                }
            }
        } catch (_: EOFException) {
            null
        }

        private const val BODY_HEADER_BYTES = Byte.SIZE_BYTES + Long.SIZE_BYTES + Int.SIZE_BYTES

        private fun checksum(bytes: ByteArray): Int = CRC32().apply { update(bytes) }.value.toInt()
    }
}

/** Stores what [MediaMuxer] needs to know about each track. */
private object TrackFormats {
    /** The parts of an encoder's format that describe the track. */
    private val INT_KEYS = listOf(
        MediaFormat.KEY_WIDTH,
        MediaFormat.KEY_HEIGHT,
        MediaFormat.KEY_COLOR_STANDARD,
        MediaFormat.KEY_COLOR_RANGE,
        MediaFormat.KEY_COLOR_TRANSFER,
        MediaFormat.KEY_SAMPLE_RATE,
        MediaFormat.KEY_CHANNEL_COUNT,
        MediaFormat.KEY_AAC_PROFILE,
        MediaFormat.KEY_BIT_RATE
    )
    private val BUFFER_KEYS = listOf("csd-0", "csd-1")

    fun encode(header: ClipJournal.Header): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeBoolean(header.audio != null)
            listOfNotNull(header.video, header.audio).forEach { writeFormat(out, it) }
        }
        return bytes.toByteArray()
    }

    fun decode(orientationHint: Int, data: ByteArray): ClipJournal.Header {
        val input = DataInputStream(data.inputStream())
        val hasAudio = input.readBoolean()
        return ClipJournal.Header(orientationHint, readFormat(input), if (hasAudio) readFormat(input) else null)
    }

    private fun writeFormat(out: DataOutputStream, format: MediaFormat) {
        out.writeUTF(format.getString(MediaFormat.KEY_MIME).orEmpty())
        val ints = INT_KEYS.filter { format.containsKey(it) }
        out.writeInt(ints.size)
        for (key in ints) {
            out.writeUTF(key)
            out.writeInt(format.getInteger(key))
        }
        val buffers = BUFFER_KEYS.mapNotNull { key -> format.getByteBuffer(key)?.let { key to it.duplicate() } }
        out.writeInt(buffers.size)
        for ((key, buffer) in buffers) {
            buffer.rewind()
            out.writeUTF(key)
            out.writeInt(buffer.remaining())
            out.write(ByteArray(buffer.remaining()).also { buffer.get(it) })
        }
    }

    private fun readFormat(input: DataInputStream) = MediaFormat().apply {
        setString(MediaFormat.KEY_MIME, input.readUTF())
        repeat(input.readInt()) { setInteger(input.readUTF(), input.readInt()) }
        repeat(input.readInt()) {
            val key = input.readUTF()
            setByteBuffer(key, ByteBuffer.wrap(ByteArray(input.readInt()).also { input.readFully(it) }))
        }
    }
}
