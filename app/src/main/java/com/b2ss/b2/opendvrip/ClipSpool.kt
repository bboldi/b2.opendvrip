package com.b2ss.b2.opendvrip

import com.b2ss.b2.opendvrip.protocol.DvrFraming
import com.b2ss.b2.opendvrip.protocol.MediaFrame
import com.b2ss.b2.opendvrip.protocol.MediaKind
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

internal data class ClipEntry(val video: Boolean, val key: Boolean, val timeUs: Long, val data: ByteArray)

/** Keeps only the preceding GOP, so a long recording does not consume unbounded RAM. */
internal class ClipSpool(private val file: File, private val fromUs: Long, private val toUs: Long) : Closeable {
    private val output = DataOutputStream(file.outputStream().buffered())
    private val gop = ArrayList<ClipEntry>()
    private var bufferedBytes = 0
    private var clock: VideoClock? = null
    private var selected = false
    private var hasKey = false
    private var videoTime: Long? = null
    private var audioTime: Long? = null
    private var fileFromUs = fromUs
    private var frameIntervalUs = 0L
    var firstTimeUs: Long? = null; private set
    var lastTimeUs: Long? = null; private set
    var videoFrames = 0L; private set
    var reachedEnd = false; private set
    var hasGaps = false; private set
    init { require(fromUs < toUs) }

    fun beginFile(fps: Double) {
        clock = VideoClock(fps)
        frameIntervalUs = (1_000_000.0 / fps).toLong()
        selected = false; hasKey = false; videoTime = null; audioTime = null
        gop.clear(); bufferedBytes = 0
        fileFromUs = maxOf(fromUs, (lastTimeUs ?: (fromUs - 1)) + 1)
    }

    fun accept(frame: MediaFrame): Boolean {
        if (frame.kind == MediaKind.PICTURE) throw IOException("Picture streams cannot be exported as H264 video")
        if (frame.kind == MediaKind.VIDEO) {
            if (frame.codecByte == 3 || frame.codecByte == 0x13) throw IOException("HEVC export has not been implemented")
            if (!hasKey && !frame.keyFrame) return true
            if (frame.keyFrame) hasKey = true
            val time = checkNotNull(clock).next(frame.rawTimestamp)
            videoTime = time
            if (time >= toUs) { reachedEnd = true; return false }
            if (!selected && frame.keyFrame) { gop.clear(); bufferedBytes = 0 }
            val entry = ClipEntry(true, frame.keyFrame, time, frame.payload)
            if (selected) write(entry) else {
                buffer(entry)
                if (time >= fileFromUs) {
                    if (gop.first().timeUs <= (lastTimeUs ?: Long.MIN_VALUE)) {
                        // An overlapping file needs a fresh keyframe before it can be appended safely.
                        hasGaps = true
                        return true
                    }
                    selected = true
                    for (buffered in gop) write(buffered)
                    gop.clear(); bufferedBytes = 0
                }
            }
        } else if (hasKey && videoTime != null) {
            val nearbyVideo = videoTime!!
            val predicted = audioTime ?: nearbyVideo
            val time = if (kotlin.math.abs(predicted - nearbyVideo) > 1_000_000) nearbyVideo else predicted
            audioTime = time + frame.payload.size * 125L
            if (time < toUs) {
                val remainingSamples = ((toUs - time) / 125).coerceAtMost(frame.payload.size.toLong()).toInt()
                val entry = ClipEntry(false, false, time, frame.payload.copyOf(remainingSamples))
                if (selected) write(entry) else buffer(entry)
            }
        }
        return true
    }

    private fun buffer(entry: ClipEntry) {
        if (entry.data.size > 32 * 1024 * 1024 - bufferedBytes) throw IOException("Recorder keyframe interval is too large to export safely")
        gop.add(entry); bufferedBytes += entry.data.size
    }
    private fun write(entry: ClipEntry) {
        if (entry.data.isEmpty()) return
        output.writeBoolean(entry.video); output.writeBoolean(entry.key)
        output.writeLong(entry.timeUs); output.writeInt(entry.data.size); output.write(entry.data)
        if (entry.video) {
            lastTimeUs?.let { if (entry.timeUs - it > frameIntervalUs * 2) hasGaps = true }
            if (firstTimeUs == null) firstTimeUs = entry.timeUs
            lastTimeUs = entry.timeUs; videoFrames++
        }
    }
    override fun close() { output.close() }
}

internal fun readClip(file: File, consume: (ClipEntry) -> Unit) {
    DataInputStream(file.inputStream().buffered()).use { input ->
        while (true) {
            val first = input.read()
            if (first < 0) return
            if (first !in 0..1) throw IOException("Invalid temporary video data")
            val key = input.readBoolean()
            val time = input.readLong()
            val size = input.readInt()
            if (size !in 1..DvrFraming.MAX_PAYLOAD_BYTES) throw IOException("Invalid temporary frame size")
            val data = ByteArray(size)
            input.readFully(data)
            consume(ClipEntry(first == 1, key, time, data))
        }
    }
}
