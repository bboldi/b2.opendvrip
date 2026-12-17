package com.b2ss.b2.opendvrip

import org.junit.Test
import com.google.gson.JsonParser
import com.b2ss.b2.opendvrip.protocol.DvrFraming
import com.b2ss.b2.opendvrip.protocol.MediaKind
import com.b2ss.b2.opendvrip.protocol.XmMediaParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class TalkTests {
    @Test
    fun `G711 encoding and talk packet framing`() {
        // Compare all 2048 positive A-law codes against a fixed reference digest.
        val positive = G711.encode(ShortArray(2048) { (it * 16).toShort() })
        val hash = MessageDigest.getInstance("SHA-256").digest(positive).joinToString("") { "%02x".format(it) }
        check(hash == "9d594141d703e9c3950a808dd59ff2ba7a2b48fd610e391c19d4527779f9d42d")
        val negative = G711.encode(ShortArray(32768) { (-it).toShort() })
        for (sample in 1..32767) {
            check(negative[sample].toInt() and 255 == positive[sample ushr 4].toInt() and 127)
        }
        check(G711.encode(shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, 0, -1, 1))
            .contentEquals(byteArrayOf(0x2a, 0xaa.toByte(), 0xd5.toByte(), 0x55, 0xd5.toByte())))
        for (action in listOf("Claim", "Start", "Stop")) {
            val expected = JsonParser.parseString("""{"Name":"OPTalk","SessionID":"0x87654321","OPTalk":{"Action":"$action","AudioFormat":{"BitRate":0,"EncodeType":"G711_ALAW","SampleBit":8,"SampleRate":8}}}""")
            check(TalkProtocol.command(0x87654321.toInt(), action) == expected)
        }
        check(runCatching { TalkProtocol.command(1, "Other") }.isFailure)
        check(runCatching { TalkProtocol.audioPacket(1, 0, ShortArray(319)) }.isFailure)
        val packet = TalkProtocol.audioPacket(0x87654321.toInt(), 0x12345678, ShortArray(320))
        val wire = ByteArrayOutputStream().also { DvrFraming.write(it, packet) }.toByteArray()
        val expectedHeader = "ff01000021436587785634120000980548010000000001fa0e024001"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        check(wire.size == 348 && wire.copyOf(28).contentEquals(expectedHeader))
        check(wire.drop(28).all { it == 0xd5.toByte() })
        val restored = DvrFraming.read(ByteArrayInputStream(wire))
        val frames = XmMediaParser().feed(restored.payload)
        check(frames.single().kind == MediaKind.AUDIO && frames.single().payload.size == 320)
    }
}
