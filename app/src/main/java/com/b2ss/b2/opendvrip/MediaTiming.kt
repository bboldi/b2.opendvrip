package com.b2ss.b2.opendvrip

import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneOffset

internal object RecorderTime {
    fun decode(value: Int): LocalDateTime = try {
        LocalDateTime.of(2000 + (value ushr 26), (value ushr 22) and 15,
            (value ushr 17) and 31, (value ushr 12) and 31, (value ushr 6) and 63, value and 63)
    } catch (_: DateTimeException) {
        throw IllegalArgumentException("Recorder sent an invalid video timestamp")
    }

    // A neutral arithmetic timeline; recorder wall time has no supplied timezone.
    fun micros(value: LocalDateTime): Long = value.toEpochSecond(ZoneOffset.UTC) * 1_000_000 + value.nano / 1000
    fun fromMicros(value: Long): LocalDateTime = LocalDateTime.ofEpochSecond(
        Math.floorDiv(value, 1_000_000), (Math.floorMod(value, 1_000_000) * 1000).toInt(), ZoneOffset.UTC)
}

internal class VideoClock(fps: Double) {
    private val interval: Double
    private var nextTime: Double? = null
    init {
        require(fps.isFinite() && fps in 0.1..240.0) { "Recorder frame rate is unavailable" }
        interval = 1_000_000.0 / fps
    }

    fun next(timestamp: Int?): Long {
        val anchor = timestamp?.let { RecorderTime.micros(RecorderTime.decode(it)).toDouble() }
        val predicted = nextTime
        require(anchor == null || predicted == null || anchor >= predicted - 1_000_000) {
            "Recorder clock moved backwards during the clip"
        }
        val result = if (predicted == null) requireNotNull(anchor) { "Waiting for a dated keyframe" }
            else maxOf(predicted, anchor ?: predicted)
        nextTime = result + interval
        return result.toLong()
    }
}

internal object G711 {
    /** Clamp the magnitude of Short.MIN_VALUE to the largest A-law input. */
    fun encode(data: ShortArray): ByteArray = ByteArray(data.size) { index ->
        val sample = data[index].toInt()
        val magnitude = minOf(kotlin.math.abs(sample), 32767)
        var segment = 0
        var limit = 255
        while (magnitude > limit && segment < 7) {
            segment++
            limit = (limit shl 1) or 1
        }
        val quantized = (magnitude ushr (if (segment < 2) 4 else segment + 3)) and 15
        val positive = 0xd5 xor ((segment shl 4) or quantized)
        (positive and if (sample < 0) 0x7f else 0xff).toByte()
    }

    fun decode(data: ByteArray): ShortArray = ShortArray(data.size) { index ->
        val value = (data[index].toInt() and 255) xor 0x55
        var sample = (value and 15) shl 4
        val segment = (value and 0x70) ushr 4
        sample += if (segment == 0) 8 else 0x108
        if (segment > 1) sample = sample shl (segment - 1)
        (if (value and 0x80 != 0) sample else -sample).toShort()
    }
}
