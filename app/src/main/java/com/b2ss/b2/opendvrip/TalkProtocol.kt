package com.b2ss.b2.opendvrip

import com.google.gson.JsonObject
import com.b2ss.b2.opendvrip.protocol.DvrPacket

internal object TalkProtocol {
    const val SAMPLE_RATE = 8000
    const val FRAME_SAMPLES = 320

    fun command(session: Int, action: String): JsonObject {
        require(action in setOf("Claim", "Start", "Stop"))
        return JsonObject().apply {
            addProperty("Name", "OPTalk")
            addProperty("SessionID", "0x" + Integer.toUnsignedString(session, 16))
            add("OPTalk", JsonObject().apply {
                addProperty("Action", action)
                add("AudioFormat", JsonObject().apply {
                    addProperty("BitRate", 0)
                    addProperty("EncodeType", "G711_ALAW")
                    addProperty("SampleBit", 8)
                    addProperty("SampleRate", 8)
                })
            })
        }
    }

    fun audioPacket(session: Int, sequence: Int, samples: ShortArray): DvrPacket {
        require(samples.size == FRAME_SAMPLES) { "Talk packets need exactly 320 mono samples" }
        val prefix = byteArrayOf(0, 0, 1, 0xfa.toByte(), 0x0e, 0x02, 0x40, 0x01)
        return DvrPacket(session, 1432, prefix + G711.encode(samples), sequence, version = 1)
    }
}
