package com.b2ss.b2.opendvrip

import java.io.ByteArrayOutputStream

internal data class VideoParameters(val width: Int, val height: Int, val framesPerSecond: Double?,
    val sarWidth: Int = 1, val sarHeight: Int = 1) {
    val displayAspect: Double get() = width.toDouble() * sarWidth / (height.toDouble() * sarHeight)
}

internal object H264 {
    fun nalUnits(data: ByteArray): List<ByteArray> {
        val ranges = ArrayList<Pair<Int, Int>>()
        var start = -1
        var i = 0
        while (i + 2 < data.size) {
            val prefix = when {
                data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte() -> 3
                i + 3 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                else -> 0
            }
            if (prefix != 0) {
                if (start >= 0 && i > start) ranges.add(start to i)
                start = i + prefix
                i = start
            } else i++
        }
        if (start >= 0 && start < data.size) ranges.add(start to data.size)
        return ranges.map { (a, b) -> data.copyOfRange(a, b) }
    }

    fun annexB(nal: ByteArray) = byteArrayOf(0, 0, 0, 1) + nal

    fun sample(units: List<ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        for (nal in units) {
            require(nal.isNotEmpty())
            val type = nal[0].toInt() and 31
            if (type == 7 || type == 8) continue
            if (type == 1 || type == 5) {
                val header = ArrayList<Byte>()
                var zeros = 0
                for (i in 1 until minOf(nal.size, 33)) {
                    val value = nal[i]
                    if (zeros >= 2 && value == 3.toByte()) zeros = 0
                    else { header.add(value); zeros = if (value == 0.toByte()) zeros + 1 else 0 }
                }
                val bits = Bits(header.toByteArray())
                bits.ue()
                require(bits.ue() % 5 != 1) { "Export of B-frame video needs recorder presentation timestamps" }
            }
            output.write(annexB(nal))
        }
        return output.toByteArray()
    }

    fun parameters(sps: ByteArray): VideoParameters {
        require(sps.size in 4..4096 && sps[0].toInt() and 31 == 7) { "Invalid H264 sequence header" }
        val rbsp = ByteArrayOutputStream()
        var zeros = 0
        for (i in 1 until sps.size) {
            val value = sps[i].toInt() and 255
            if (zeros >= 2 && value == 3) {
                require(i + 1 < sps.size && (sps[i + 1].toInt() and 255) <= 3)
                zeros = 0
            } else {
                rbsp.write(value)
                zeros = if (value == 0) zeros + 1 else 0
            }
        }
        val bits = Bits(rbsp.toByteArray())
        val profile = bits.read(8)
        bits.read(8)
        bits.read(8)
        require(bits.ue() <= 31)
        var chroma = 1
        var separateColourPlane = false
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135, 144)) {
            chroma = bits.ue()
            require(chroma in 0..3)
            if (chroma == 3) separateColourPlane = bits.flag()
            require(bits.ue() <= 6 && bits.ue() <= 6)
            bits.flag()
            if (bits.flag()) {
                repeat(if (chroma == 3) 12 else 8) { index ->
                    if (bits.flag()) {
                        var last = 8
                        var next = 8
                        repeat(if (index < 6) 16 else 64) {
                            if (next != 0) next = (last + bits.se() + 256) and 255
                            if (next != 0) last = next
                        }
                    }
                }
            }
        }
        require(bits.ue() <= 12)
        when (bits.ue()) {
            0 -> require(bits.ue() <= 12)
            1 -> {
                bits.flag(); bits.se(); bits.se()
                val cycle = bits.ue()
                require(cycle <= 255)
                repeat(cycle) { bits.se() }
            }
            2 -> Unit
            else -> error("Invalid H264 picture order")
        }
        require(bits.ue() <= 16)
        bits.flag()
        val columns = bits.ue() + 1
        val rows = bits.ue() + 1
        require(columns in 1..512 && rows in 1..512)
        val progressive = bits.flag()
        if (!progressive) bits.flag()
        bits.flag()
        var cropX = 0
        var cropY = 0
        if (bits.flag()) {
            val left = bits.ue(); val right = bits.ue()
            val top = bits.ue(); val bottom = bits.ue()
            require(listOf(left, right, top, bottom).all { it <= 8192 })
            val cropChroma = if (separateColourPlane) 0 else chroma
            val horizontalUnit = if (cropChroma == 1 || cropChroma == 2) 2 else 1
            val verticalUnit = (if (cropChroma == 1) 2 else 1) * if (progressive) 1 else 2
            cropX = (left + right) * horizontalUnit
            cropY = (top + bottom) * verticalUnit
        }
        val width = columns * 16 - cropX
        val height = rows * 16 * (if (progressive) 1 else 2) - cropY
        require(width in 1..8192 && height in 1..8192)
        var fps: Double? = null
        var sar = 1 to 1
        if (bits.flag()) {
            if (bits.flag()) {
                val idc = bits.read(8)
                sar = if (idc == 255) bits.read(16) to bits.read(16) else when (idc) {
                    2 -> 12 to 11; 3 -> 10 to 11; 4 -> 16 to 11; 5 -> 40 to 33
                    6 -> 24 to 11; 7 -> 20 to 11; 8 -> 32 to 11; 9 -> 80 to 33
                    10 -> 18 to 11; 11 -> 15 to 11; 12 -> 64 to 33; 13 -> 160 to 99
                    14 -> 4 to 3; 15 -> 3 to 2; 16 -> 2 to 1
                    else -> 1 to 1
                }
                require(sar.first > 0 && sar.second > 0) { "Invalid H264 pixel aspect ratio" }
            }
            if (bits.flag()) bits.flag()
            if (bits.flag()) {
                bits.read(3); bits.flag()
                if (bits.flag()) { bits.read(8); bits.read(8); bits.read(8) }
            }
            if (bits.flag()) { bits.ue(); bits.ue() }
            if (bits.flag()) {
                val tick = bits.unsigned32()
                val scale = bits.unsigned32()
                val fixedRate = bits.flag()
                if (fixedRate && progressive && tick > 0 && scale > 0) {
                    fps = (scale.toDouble() / (2.0 * tick)).takeIf { it in 0.1..240.0 }
                }
            }
        }
        return VideoParameters(width, height, fps, sar.first, sar.second)
    }

    private class Bits(private val bytes: ByteArray) {
        private var position = 0
        fun read(count: Int): Int {
            require(count in 0..31 && position + count <= bytes.size * 8) { "Truncated H264 sequence header" }
            var result = 0
            repeat(count) {
                result = (result shl 1) or ((bytes[position / 8].toInt() ushr (7 - position % 8)) and 1)
                position++
            }
            return result
        }
        fun flag() = read(1) != 0
        fun unsigned32() = (read(16).toLong() shl 16) or read(16).toLong()
        fun ue(): Int {
            var zeros = 0
            while (!flag()) { zeros++; require(zeros <= 24) { "H264 field is too large" } }
            return (1 shl zeros) - 1 + read(zeros)
        }
        fun se(): Int = ue().let { if (it and 1 == 0) -(it / 2) else (it + 1) / 2 }
    }
}
