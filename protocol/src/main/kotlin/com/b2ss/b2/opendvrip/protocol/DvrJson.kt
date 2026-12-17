package com.b2ss.b2.opendvrip.protocol

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

object DvrJson {
    private val gson = GsonBuilder().disableHtmlEscaping().setStrictness(Strictness.STRICT).create()

    fun encode(body: JsonObject): ByteArray = (gson.toJson(body) + "\n").toByteArray(Charsets.UTF_8)

    // The login payload uses modified UTF-8, including for supplementary characters.
    internal fun encodeLogin(body: JsonObject): ByteArray = encodeModifiedUtf8(gson.toJson(body) + "\n")

    fun decode(payload: ByteArray): JsonObject {
        var end = payload.size
        // Only zero padding may follow a NUL terminator.
        while (end > 0 && when (payload[end - 1].toInt()) { 0, 9, 10, 13, 32 -> true; else -> false }) end--
        if ((0 until end).any { payload[it].toInt() == 0 }) throw ProtocolException("Recorder JSON contains embedded NUL data.")
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(payload, 0, end)).toString()
        } catch (_: CharacterCodingException) {
            throw ProtocolException("Recorder replied with invalid UTF-8 JSON.")
        }
        return try {
            gson.fromJson(text, JsonObject::class.java) ?: throw ProtocolException("Recorder returned an empty JSON object.")
        } catch (_: JsonParseException) {
            throw ProtocolException("Recorder returned malformed JSON.")
        }
    }

    fun integer(body: JsonObject, name: String): Int {
        val value = body.get(name)
        if (value == null || !value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) {
            throw ProtocolException("Recorder response is missing integer $name.")
        }
        return try { value.asBigDecimal.intValueExact() } catch (_: ArithmeticException) {
            throw ProtocolException("Recorder response has an invalid integer $name.")
        } catch (_: NumberFormatException) {
            throw ProtocolException("Recorder response has an invalid integer $name.")
        }
    }
}
