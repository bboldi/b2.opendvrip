package com.b2ss.b2.opendvrip.protocol

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class MediaKind { VIDEO, AUDIO, PICTURE }

data class MediaFrame(
    val kind: MediaKind,
    val payload: ByteArray,
    val keyFrame: Boolean = false,
    val rawTimestamp: Int? = null,
    val codecByte: Int? = null,
)

/** Parses inner media frames after the DVR transport's 20-byte envelope is removed. */
class XmMediaParser(private val allowFileHeader: Boolean = false) {
    private val header = ByteArray(16)
    private var headerBytes = 0
    private var headerLength = 4
    private var payload: ByteArray? = null
    private var payloadBytes = 0
    private var failed = false
    private var finished = false
    private var atStart = true
    private var fileHeaderRemaining = 0

    fun feed(chunk: ByteArray): List<MediaFrame> {
        if (failed) throw ProtocolException("Media parser cannot continue after malformed input.")
        check(!finished) { "Media parser has finished." }
        val result = ArrayList<MediaFrame>()
        var offset = 0
        try {
            while (offset < chunk.size) {
                if (fileHeaderRemaining > 0) {
                    // This recorder's 264DV wrapper is 1024 bytes followed by four zero padding bytes.
                    val count = minOf(fileHeaderRemaining, chunk.size - offset)
                    for (i in 0 until count) {
                        if (fileHeaderRemaining - i <= 4 && chunk[offset + i] != 0.toByte()) {
                            throw ProtocolException("Unsupported recorder download header padding.")
                        }
                    }
                    fileHeaderRemaining -= count; offset += count
                    continue
                }
                val body = payload
                if (body == null) {
                    val count = minOf(headerLength - headerBytes, chunk.size - offset)
                    chunk.copyInto(header, headerBytes, offset, offset + count)
                    headerBytes += count
                    offset += count
                    if (headerBytes < headerLength) continue
                    if (headerLength == 5) {
                        if (header[4] != 'V'.code.toByte()) throw ProtocolException("Unsupported recorder download header.")
                        fileHeaderRemaining = 1028 - 5
                        headerBytes = 0; headerLength = 4; atStart = false
                        continue
                    }
                    if (headerLength == 4) {
                        if (atStart && allowFileHeader && header[0] == '2'.code.toByte() && header[1] == '6'.code.toByte() &&
                            header[2] == '4'.code.toByte() && header[3] == 'D'.code.toByte()) {
                            headerLength = 5
                            continue
                        }
                        atStart = false
                        if (header[0].toInt() != 0 || header[1].toInt() != 0 || header[2].toInt() != 1) {
                            throw ProtocolException("Invalid recorder media frame prefix.")
                        }
                        headerLength = when (tag()) {
                            0xfc, 0xfe -> 16
                            0xfd, 0xfa -> 8
                            else -> throw ProtocolException("Unsupported recorder media frame type.")
                        }
                        continue
                    }
                    val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                    val length = when (tag()) {
                        0xfc, 0xfe -> fields.getInt(12)
                        0xfd -> fields.getInt(4)
                        else -> fields.getShort(6).toInt() and 65535
                    }
                    if (length !in 0..DvrFraming.MAX_PAYLOAD_BYTES) throw ProtocolException("Recorder media frame length is out of bounds.")
                    payload = ByteArray(length)
                    if (length == 0) result.add(completeFrame())
                } else {
                    val count = minOf(body.size - payloadBytes, chunk.size - offset)
                    chunk.copyInto(body, payloadBytes, offset, offset + count)
                    payloadBytes += count
                    offset += count
                    if (payloadBytes == body.size) result.add(completeFrame())
                }
            }
        } catch (error: ProtocolException) {
            failed = true
            payload = null
            throw error
        }
        return result
    }

    fun finish() {
        if (failed) throw ProtocolException("Media stream contained malformed input.")
        finished = true
        if (headerBytes != 0 || payload != null || fileHeaderRemaining != 0) throw EOFException("Recorder media stream ended inside a frame or file header.")
    }

    private fun tag() = header[3].toInt() and 255

    private fun completeFrame(): MediaFrame {
        val type = tag()
        val frame = MediaFrame(
            when (type) { 0xfa -> MediaKind.AUDIO; 0xfe -> MediaKind.PICTURE; else -> MediaKind.VIDEO },
            checkNotNull(payload),
            keyFrame = type == 0xfc,
            rawTimestamp = if (type == 0xfc) ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(8) else null,
            codecByte = if (type == 0xfc) header[4].toInt() and 255 else null,
        )
        headerBytes = 0
        headerLength = 4
        payload = null
        payloadBytes = 0
        return frame
    }
}
