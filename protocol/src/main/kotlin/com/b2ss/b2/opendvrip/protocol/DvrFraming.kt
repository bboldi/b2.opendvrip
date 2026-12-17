package com.b2ss.b2.opendvrip.protocol

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ProtocolException(message: String) : IOException(message)

data class DvrPacket(
    val session: Int,
    val command: Int,
    val payload: ByteArray,
    val sequence: Int = 0,
    val version: Int = 0,
    val flags: Int = 0,
    val reserved: Int = 0,
)

object DvrFraming {
    const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024

    fun read(input: InputStream): DvrPacket {
        val header = ByteArray(20)
        readFully(input, header)
        // The recorder also sends version 1 for JSON control replies, including login.
        if (header[0].toInt() and 255 != 255 || header[1].toInt() !in 0..1) {
            val prefix = header.take(4).joinToString(" ") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            throw ProtocolException("Unsupported recorder packet header: $prefix.")
        }
        val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val length = fields.getInt(16)
        if (length !in 0..MAX_PAYLOAD_BYTES) throw ProtocolException("Recorder packet length is out of bounds.")
        val payload = ByteArray(length)
        readFully(input, payload)
        return DvrPacket(fields.getInt(4), fields.getShort(14).toInt() and 65535, payload,
            fields.getInt(8), header[1].toInt(), fields.getShort(12).toInt() and 65535,
            fields.getShort(2).toInt() and 65535)
    }

    fun write(output: OutputStream, packet: DvrPacket) {
        require(packet.command in 0..65535 && packet.version in 0..1 && packet.flags in 0..65535)
        require(packet.reserved in 0..65535)
        require(packet.payload.size <= MAX_PAYLOAD_BYTES) { "Recorder request is too large." }
        val header = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .put(0xff.toByte()).put(packet.version.toByte()).putShort(packet.reserved.toShort())
            .putInt(packet.session).putInt(packet.sequence).putShort(packet.flags.toShort())
            .putShort(packet.command.toShort()).putInt(packet.payload.size).array()
        output.write(header)
        output.write(packet.payload)
        output.flush()
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val count = input.read(buffer, offset, buffer.size - offset)
            if (count < 0) throw EOFException("Recorder closed the stream before a complete packet arrived.")
            if (count == 0) {
                val value = input.read()
                if (value < 0) throw EOFException("Recorder closed the stream before a complete packet arrived.")
                buffer[offset++] = value.toByte()
            } else {
                offset += count
            }
        }
    }
}
