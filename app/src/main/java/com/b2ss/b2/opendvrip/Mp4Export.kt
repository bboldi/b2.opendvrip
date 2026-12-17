package com.b2ss.b2.opendvrip

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object Mp4Export {
    /** Staging audio first allows silent and delayed-audio recordings without dropping either track. */
    fun write(source: File, audioFile: File, destination: FileDescriptor, cancelled: () -> Boolean): Boolean {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var firstTime: Long? = null
        var hasAudio = false
        readClip(source) { entry ->
            checkCancellation(cancelled)
            if (!entry.video) hasAudio = true else {
                if (firstTime == null) firstTime = entry.timeUs
                for (nal in H264.nalUnits(entry.data)) {
                    when (nal[0].toInt() and 31) {
                        7 -> { require(sps == null || nal.contentEquals(sps)) { "Video format changes inside the selected range; export separate clips" }; sps = nal }
                        8 -> { require(pps == null || nal.contentEquals(pps)) { "Video format changes inside the selected range; export separate clips" }; pps = nal }
                    }
                }
            }
        }
        val sequence = requireNotNull(sps) { "The recording has no H264 sequence header" }
        val picture = requireNotNull(pps) { "The recording has no H264 picture header" }
        val origin = requireNotNull(firstTime) { "No video was received for this range" }
        val parameters = H264.parameters(sequence)
        val audioFormat = if (hasAudio) encodeAudio(source, audioFile, origin, cancelled) else null
        val muxer = MediaMuxer(destination, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, parameters.width, parameters.height).apply {
                setInteger("sar-width", parameters.sarWidth)
                setInteger("sar-height", parameters.sarHeight)
                setByteBuffer("csd-0", ByteBuffer.wrap(H264.annexB(sequence)))
                setByteBuffer("csd-1", ByteBuffer.wrap(H264.annexB(picture)))
            }
            val videoTrack = muxer.addTrack(format)
            val audioTrack = audioFormat?.let { muxer.addTrack(it) }
            muxer.start(); started = true
            val info = MediaCodec.BufferInfo()
            var lastVideo = -1L
            readClip(source) { entry ->
                checkCancellation(cancelled)
                if (entry.video) {
                    val pts = entry.timeUs - origin
                    require(pts > lastVideo) { "Recording video timestamps overlap" }
                    val sample = H264.sample(H264.nalUnits(entry.data))
                    if (sample.isNotEmpty()) {
                        info.set(0, sample.size, pts, if (entry.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        muxer.writeSampleData(videoTrack, ByteBuffer.wrap(sample), info)
                        lastVideo = pts
                    }
                }
            }
            if (audioTrack != null) readClip(audioFile) { entry ->
                checkCancellation(cancelled)
                info.set(0, entry.data.size, entry.timeUs, 0)
                muxer.writeSampleData(audioTrack, ByteBuffer.wrap(entry.data), info)
            }
            muxer.stop(); started = false
            return hasAudio
        } finally {
            if (started) runCatching { muxer.stop() }
            muxer.release()
        }
    }

    private fun encodeAudio(source: File, destination: File, origin: Long, cancelled: () -> Boolean): MediaFormat {
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var format: MediaFormat? = null
        var endSeen = false
        val info = MediaCodec.BufferInfo()
        var lastTime = -1L
        var encoderOffset: Long? = null
        var nextInputTime = 0L
        try {
            encoder.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 8000, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 24000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            DataOutputStream(destination.outputStream().buffered()).use { output ->
                fun drain(wait: Long = 0) {
                    var index = encoder.dequeueOutputBuffer(info, wait)
                    while (index != MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            check(format == null) { "Audio encoder changed format mid-clip" }
                            format = encoder.outputFormat
                        } else if (index >= 0) {
                            try {
                                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    val buffer = checkNotNull(encoder.getOutputBuffer(index))
                                    buffer.position(info.offset); buffer.limit(info.offset + info.size)
                                    val bytes = ByteArray(info.size); buffer.get(bytes)
                                    if (encoderOffset == null) encoderOffset = maxOf(0L, -info.presentationTimeUs)
                                    val time = info.presentationTimeUs + encoderOffset!!
                                    require(time > lastTime) { "Audio encoder returned overlapping timestamps" }
                                    output.writeBoolean(false); output.writeBoolean(false)
                                    output.writeLong(time); output.writeInt(bytes.size); output.write(bytes)
                                    lastTime = time
                                }
                                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) endSeen = true
                            } finally { encoder.releaseOutputBuffer(index, false) }
                        }
                        index = encoder.dequeueOutputBuffer(info, 0)
                    }
                }
                fun inputBuffer(): Int {
                    val deadline = System.nanoTime() + 10_000_000_000
                    while (true) {
                        checkCancellation(cancelled)
                        val index = encoder.dequeueInputBuffer(10_000)
                        if (index >= 0) return index
                        drain()
                        if (System.nanoTime() > deadline) throw IOException("Audio encoding stalled")
                    }
                }
                readClip(source) { entry ->
                    if (!entry.video) {
                        val pcm = G711.decode(entry.data)
                        var offset = 0
                        val beginning = maxOf(0L, entry.timeUs - origin)
                        require(beginning >= nextInputTime - 125) { "Recording audio timestamps overlap" }
                        while (offset < pcm.size) {
                            val index = inputBuffer()
                            val buffer = checkNotNull(encoder.getInputBuffer(index)).apply { clear(); order(ByteOrder.LITTLE_ENDIAN) }
                            val samples = minOf(pcm.size - offset, buffer.remaining() / 2)
                            check(samples > 0)
                            for (i in offset until offset + samples) buffer.putShort(pcm[i])
                            encoder.queueInputBuffer(index, 0, samples * 2, beginning + offset * 125L, 0)
                            offset += samples
                            drain()
                        }
                        nextInputTime = beginning + pcm.size * 125L
                    }
                }
                val eos = inputBuffer()
                encoder.queueInputBuffer(eos, 0, 0, nextInputTime, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                val deadline = System.nanoTime() + 10_000_000_000
                while (!endSeen) {
                    checkCancellation(cancelled)
                    drain(10_000)
                    if (System.nanoTime() > deadline) throw IOException("Audio encoder did not finish")
                }
                require(lastTime >= 0) { "Audio encoder produced no playable audio" }
            }
            return requireNotNull(format) { "Audio encoder supplied no output format" }
        } finally {
            runCatching { encoder.stop() }
            encoder.release()
        }
    }

    private fun checkCancellation(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("Export cancelled")
    }
}
