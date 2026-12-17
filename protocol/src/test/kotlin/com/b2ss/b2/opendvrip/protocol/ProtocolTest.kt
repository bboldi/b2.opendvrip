package com.b2ss.b2.opendvrip.protocol

import org.junit.Test
import com.google.gson.JsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun frame(command: Int, text: String, session: Int = 0x12345678, version: Int = 0): ByteArray {
    val body = text.toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(20 + body.size).order(ByteOrder.LITTLE_ENDIAN)
        .put(0xff.toByte()).put(version.toByte()).putShort(0)
        .putInt(session).putInt(0).putShort(0).putShort(command.toShort())
        .putInt(body.size).put(body).array()
}

private val successfulLogin = frame(1001, "{\"Ret\":100,\"ChannelNum\":8,\"AliveInterval\":20}\n")

private class ShortReads(data: ByteArray) : ByteArrayInputStream(data) {
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, minOf(length, 3))
}

private inline fun <reified T : Throwable> fails(block: () -> Unit): T {
    try {
        block()
    } catch (error: Throwable) {
        check(error is T) { "Expected ${T::class.java.simpleName}, got ${error::class.java.simpleName}" }
        return error
    }
    error("Expected ${T::class.java.simpleName}")
}

class ProtocolTest {
    @Test
    fun `password transform matches independent digest fixtures`() {
        check(DvrPassword.transform("") == "tlJwpbo6")
        check(DvrPassword.transform("admin") == "6QNMIQGe")
        check(DvrPassword.transform("password") == "mF95aD4o")
        check(DvrPassword.transform("123456") == "nTBCS19C")
        check(DvrPassword.transform("pässword") == "g8BTVnV0")
        check(DvrPassword.transform("🔒pass") == "RzHZL1Kl")
    }

    @Test
    fun `credentials validate encoded byte limits and redact diagnostics`() {
        fails<IllegalArgumentException> { Credentials("ad\u0000min", "password") }
        fails<IllegalArgumentException> { Credentials("admin", "pass\u0000word") }
        Credentials("中".repeat(33), "")
        Credentials("🔒".repeat(16) + "abc", "")
        fails<IllegalArgumentException> { Credentials("中".repeat(34), "") }
        fails<IllegalArgumentException> { Credentials("🔒".repeat(17), "") }
        fails<IllegalArgumentException> { Credentials("admin", "é".repeat(128)) }
        fails<IllegalArgumentException> { Credentials("u".repeat(100), "") }
        fails<IllegalArgumentException> { Credentials("admin", "p".repeat(256)) }
        check(!Credentials("admin", "private-value").toString().contains("private-value"))
    }

    @Test
    fun `connection validates endpoint before opening a socket`() {
        fails<IllegalArgumentException> { DvrConnection(" ") }
        fails<IllegalArgumentException> { DvrConnection("192.0.2.10", 0) }
        fails<IllegalArgumentException> { DvrConnection("192.0.2.10", 65536) }
        fails<IllegalArgumentException> { DvrConnection("http://192.0.2.10") }
    }

    @Test
    fun `packet writer matches literal 20-byte little-endian header`() {
        val output = ByteArrayOutputStream()
        DvrFraming.write(output, DvrPacket(0x12345678, 1000, byteArrayOf(0x7b, 0x7d, 0x0a)))
        check(output.toByteArray().contentEquals(bytes("ff000000 78563412 00000000 0000 e803 03000000 7b7d0a")))
    }

    @Test
    fun `packet reader handles fragmented TCP reads and coalesced frames`() {
        val input = ShortReads(bytes("ff000000 78563412 00000000 0000 e903 03000000 7b7d0a") +
            bytes("ff010000 78563412 00000000 0000 8505 02000000 aabb"))
        val first = DvrFraming.read(input)
        check(first.command == 1001 && first.session == 0x12345678 && first.version == 0)
        check(first.payload.contentEquals(byteArrayOf(0x7b, 0x7d, 0x0a)))
        val second = DvrFraming.read(input)
        check(second.command == 1413 && second.version == 1)
        check(second.payload.contentEquals(bytes("aabb")))
        fails<EOFException> { DvrFraming.read(input) }
    }

    @Test
    fun `packet reader rejects truncated, invalid and oversized frames`() {
        fails<EOFException> { DvrFraming.read(ByteArrayInputStream(bytes("ff000000"))) }
        fails<EOFException> { DvrFraming.read(ByteArrayInputStream(bytes("ff000000 00000000 00000000 0000 e903 02000000 aa"))) }
        fails<ProtocolException> { DvrFraming.read(ByteArrayInputStream(bytes("fe000000 00000000 00000000 0000 e903 00000000"))) }
        fails<ProtocolException> { DvrFraming.read(ByteArrayInputStream(bytes("ff020000 00000000 00000000 0000 e903 00000000"))) }
        fails<ProtocolException> { DvrFraming.read(ByteArrayInputStream(bytes("ff000000 00000000 00000000 0000 e903 ffffffff"))) }
        fails<ProtocolException> { DvrFraming.read(ByteArrayInputStream(bytes("ff000000 00000000 00000000 0000 e903 01000001"))) }
    }

    @Test
    fun `recorder media header accepts nonzero reserved bytes without changing payload boundaries`() {
        val wire = bytes("ff010100 78563412 00000000 0000 8405 04000000 00000165")
        val input = ShortReads(wire + successfulLogin)
        val media = DvrFraming.read(input)
        check(media.version == 1 && media.command == 1412 && media.session == 0x12345678)
        check(media.payload.contentEquals(bytes("00000165")))
        check(DvrFraming.read(input).command == 1001)
        val output = ByteArrayOutputStream()
        DvrFraming.write(output, media)
        check(output.toByteArray().contentEquals(wire))
    }

    @Test
    fun `login writes transformed credentials and adopts confirmed session`() {
        val output = ByteArrayOutputStream()
        val client = DvrClient(ShortReads(successfulLogin), output)
        val info = client.login(Credentials("admin", "password"))
        check(info == LoginInfo(0x12345678, 8, 20))
        check(client.loginInfo == info)
        val sent = DvrFraming.read(ByteArrayInputStream(output.toByteArray()))
        check(sent.command == 1000 && sent.session == 0 && sent.version == 0)
        check(String(sent.payload, Charsets.UTF_8) ==
            "{\"EncryptType\":\"MD5\",\"LoginType\":\"DVRIP-Mobile\",\"PassWord\":\"mF95aD4o\",\"UserName\":\"admin\"}\n")
        client.close()
        check(client.loginInfo == null)
    }

    @Test
    fun `authenticated request preserves caller data and checks the reply`() {
        val output = ByteArrayOutputStream()
        val input = successfulLogin + frame(1007, "{\"Ret\":100,\"Name\":\"KeepAlive\"}\n")
        DvrClient(ShortReads(input), output).use { client ->
            client.login(Credentials("admin", ""))
            val body = JsonObject().apply { addProperty("Name", "KeepAlive"); addProperty("session_id", "0x12345678") }
            val reply = client.request(1006, body)
            check(reply.get("Ret").asInt == 100)
            check(body.size() == 2)
            val requests = ByteArrayInputStream(output.toByteArray())
            DvrFraming.read(requests)
            val sent = DvrFraming.read(requests)
            check(sent.command == 1006 && sent.session == 0x12345678)
        }
    }

    @Test
    fun `login preserves modified UTF-8 credentials and escapes username JSON`() {
        val output = ByteArrayOutputStream()
        DvrClient(ByteArrayInputStream(successfulLogin), output).use { client ->
            client.login(Credentials("用户🔒\"\\\n", "🔒pass"))
            val request = DvrFraming.read(ByteArrayInputStream(output.toByteArray()))
            val expected = bytes("7b22456e637279707454797065223a224d4435222c224c6f67696e54797065223a2244565249502d4d6f62696c65222c2250617373576f7264223a22527a485a4c314b6c222c22557365724e616d65223a22e794a8e688b7eda0bdedb4925c225c5c5c6e227d0a")
            check(request.payload.contentEquals(expected))
        }
    }

    @Test
    fun `request before login has no wire effect`() {
        val output = ByteArrayOutputStream()
        val client = DvrClient(ByteArrayInputStream(successfulLogin), output)
        fails<IllegalStateException> { client.request(1006, JsonObject()) }
        check(output.size() == 0)
        client.close()
    }

    @Test
    fun `unconfirmed command sends once and closes without waiting for an invented reply`() {
        val output = ByteArrayOutputStream()
        val client = DvrClient(ByteArrayInputStream(successfulLogin), output)
        client.login(Credentials("admin", ""))
        client.sendOnly(1450, JsonObject().apply { addProperty("Name", "OPMachine") })
        val requests = ByteArrayInputStream(output.toByteArray())
        DvrFraming.read(requests)
        val sent = DvrFraming.read(requests)
        check(sent.command == 1450 && sent.session == 0x12345678)
        check(client.loginInfo == null)
        fails<IOException> { client.request(1006, JsonObject()) }
        check(requests.available() == 0)
    }

    @Test
    fun `unconfirmed pulse attempts stop on the same session even when interrupted`() {
        val output = object : ByteArrayOutputStream() {
            var interruptOnFlush = false
            override fun flush() {
                if (interruptOnFlush) { interruptOnFlush = false; Thread.currentThread().interrupt() }
            }
        }
        val client = DvrClient(ByteArrayInputStream(successfulLogin), output)
        client.login(Credentials("admin", ""))
        output.interruptOnFlush = true
        try {
            fails<IOException> { client.sendPulse(1400,
                JsonObject().apply { addProperty("Action", "Start") },
                JsonObject().apply { addProperty("Action", "Stop") }) }
            check(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
        val requests = ByteArrayInputStream(output.toByteArray())
        DvrFraming.read(requests)
        val start = DvrFraming.read(requests)
        val stop = DvrFraming.read(requests)
        check(start.command == 1400 && stop.command == 1400 && start.session == stop.session)
        check(DvrJson.decode(stop.payload)["Action"].asString == "Stop")
        check(client.loginInfo == null && requests.available() == 0)
    }

    @Test
    fun `failed authentication closes the connection and retains only error code`() {
        var closed = false
        val input = object : ByteArrayInputStream(frame(1001, "{\"Ret\":206,\"Message\":\"untrusted-secret\"}")) {
            override fun close() { closed = true }
        }
        val client = DvrClient(input, ByteArrayOutputStream())
        val failure = fails<AuthenticationException> { client.login(Credentials("admin", "private-value")) }
        check(failure.returnCode == 206)
        check(!failure.toString().contains("untrusted-secret") && !failure.toString().contains("private-value"))
        check(client.loginInfo == null && closed)
        fails<IOException> { client.login(Credentials("admin", "")) }
    }

    @Test
    fun `invalid login metadata does not become an authenticated session`() {
        for (body in listOf("{}", "{\"Ret\":100}", "{\"Ret\":100,\"ChannelNum\":-1,\"AliveInterval\":20}",
            "{\"Ret\":100,\"ChannelNum\":8,\"AliveInterval\":0}", "{\"Ret\":100.1,\"ChannelNum\":8,\"AliveInterval\":20}")) {
            val client = DvrClient(ByteArrayInputStream(frame(1001, body)), ByteArrayOutputStream())
            fails<ProtocolException> { client.login(Credentials("admin", "")) }
            check(client.loginInfo == null)
        }
    }

    @Test
    fun `version-one control replies authenticate and complete requests`() {
        val login = frame(1001, "{\"Ret\":100,\"ChannelNum\":8,\"AliveInterval\":20}", version = 1)
        val reply = frame(1007, "{\"Ret\":100}", version = 1)
        DvrClient(ByteArrayInputStream(login + reply), ByteArrayOutputStream()).use { client ->
            check(client.login(Credentials("admin", "")).channelCount == 8)
            check(client.request(1006, JsonObject()).get("Ret").asInt == 100)
        }
        val refused = DvrClient(ByteArrayInputStream(frame(1001, "{\"Ret\":206}", version = 1)), ByteArrayOutputStream())
        check(fails<AuthenticationException> { refused.login(Credentials("admin", "")) }.returnCode == 206)
        check(refused.loginInfo == null)
    }

    @Test
    fun `unexpected reply commands, sessions and binary payloads fail closed`() {
        for (reply in listOf(frame(1009, "{\"Ret\":100}"), frame(1007, "{\"Ret\":100}", 5),
            frame(1007, "\u0000\u0000\u0001\u00fc", version = 1),
            frame(1007, "{\"Ret\":100}", version = 1).also { it[12] = 1 })) {
            val client = DvrClient(ByteArrayInputStream(successfulLogin + reply), ByteArrayOutputStream())
            client.login(Credentials("admin", ""))
            fails<ProtocolException> { client.request(1006, JsonObject()) }
            check(client.loginInfo == null)
        }
    }

    @Test
    fun `unexpected reply diagnostics contain header metadata without response data`() {
        val body = "{\"Ret\":100,\"private\":\"untrusted-secret\"}"
        val client = DvrClient(ByteArrayInputStream(frame(1009, body, version = 1)), ByteArrayOutputStream())
        val failure = fails<ProtocolException> { client.login(Credentials("admin", "private-value")) }
        val message = checkNotNull(failure.message)
        check(message.contains("expected=1001, command=1009, version=1, flags=0, bytes=${body.length}"))
        check(!message.contains("untrusted-secret") && !message.contains("private-value"))
        check(!message.contains("12345678") && !message.contains("305419896"))
    }

    @Test
    fun `malformed and trailing JSON are rejected rather than partially accepted`() {
        for (body in listOf("{Ret:100}", "{\"Ret\":100}{}", "null", "[]", "{\"Ret\":100,}", "{\"Ret\":\"100\"}")) {
            val client = DvrClient(ByteArrayInputStream(successfulLogin + frame(1007, body)), ByteArrayOutputStream())
            client.login(Credentials("admin", ""))
            fails<ProtocolException> { client.request(1006, JsonObject()) }
            check(client.loginInfo == null)
        }
    }

    @Test
    fun `C-string JSON padding is accepted without hiding embedded data`() {
        val padded = successfulLogin + frame(1007, "{\"Ret\":100}\n\u0000\u0000 \r\n")
        DvrClient(ByteArrayInputStream(padded), ByteArrayOutputStream()).use { client ->
            client.login(Credentials("admin", ""))
            check(client.request(1006, JsonObject()).get("Ret").asInt == 100)
        }
        for (text in listOf("{\"Ret\":100}\u0000{\"Ret\":206}", "{\"Re\u0000t\":100}")) {
            fails<ProtocolException> { DvrJson.decode(text.toByteArray()) }
        }
        fails<ProtocolException> { DvrJson.decode(bytes("7b22526574223a3130302c2278223a22ff227d")) }
    }

    @Test
    fun `timeout closes transport without losing the original timeout type`() {
        var closed = false
        val input = object : InputStream() {
            override fun read(): Int = throw SocketTimeoutException("test timeout")
            override fun close() { closed = true }
        }
        val client = DvrClient(input, ByteArrayOutputStream())
        fails<SocketTimeoutException> { client.login(Credentials("admin", "")) }
        check(closed)
    }

    @Test
    fun `close can cancel an in-flight read without waiting for the request lock`() {
        val reading = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val done = CountDownLatch(1)
        var failure: Throwable? = null
        val input = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                check(closing.await(2, TimeUnit.SECONDS)) { "close did not interrupt read" }
                throw IOException("closed")
            }
            override fun close() { closing.countDown() }
        }
        val client = DvrClient(input, ByteArrayOutputStream())
        val worker = thread {
            try { client.login(Credentials("admin", "")) } catch (error: Throwable) { failure = error }
            finally { done.countDown() }
        }
        check(reading.await(2, TimeUnit.SECONDS))
        client.close()
        check(done.await(2, TimeUnit.SECONDS))
        worker.join()
        check(failure is IOException)
    }

    @Test
    fun `media parser handles arbitrary split points without changing payloads`() {
        val recording = bytes("000001fc 0019503c 78563412 05000000 0000000165 000001fd 04000000 00000141 000001fa 0000 0300 112233")
        val parser = XmMediaParser()
        val frames = recording.flatMap { parser.feed(byteArrayOf(it)) }
        parser.finish()
        check(frames.size == 3)
        check(frames[0].kind == MediaKind.VIDEO && frames[0].keyFrame)
        check(frames[0].codecByte == 0 && frames[0].rawTimestamp == 0x12345678)
        check(frames[0].payload.contentEquals(bytes("0000000165")))
        check(frames[1].kind == MediaKind.VIDEO && !frames[1].keyFrame && frames[1].rawTimestamp == null)
        check(frames[1].payload.contentEquals(bytes("00000141")))
        check(frames[2].kind == MediaKind.AUDIO && frames[2].payload.contentEquals(bytes("112233")))
        val whole = XmMediaParser().feed(recording)
        check(whole.size == frames.size)
        check(whole.zip(frames).all { (a, b) -> a.payload.contentEquals(b.payload) })
    }

    @Test
    fun `media parser preserves picture payload and raw codec metadata`() {
        val parser = XmMediaParser()
        val frames = parser.feed(bytes("000001fc 13000000 01000000 02000000 aabb 000001fe 00000000 02000000 03000000 ffd8ff"))
        parser.finish()
        check(frames[0].codecByte == 0x13 && frames[0].payload.contentEquals(bytes("aabb")))
        check(frames[1].kind == MediaKind.PICTURE && frames[1].payload.contentEquals(bytes("ffd8ff")))
    }

    @Test
    fun `media parser detects incomplete frames at EOF`() {
        for (raw in listOf("00", "000001fc 00000000", "000001fd 02000000 aa")) {
            val parser = XmMediaParser()
            check(parser.feed(bytes(raw)).isEmpty())
            fails<EOFException> { parser.finish() }
        }
    }

    @Test
    fun `media parser rejects unrecognized framing and oversized lengths`() {
        for (raw in listOf("010001fc", "000001ff", "000001fd ffffffff", "000001fd 01000001")) {
            val parser = XmMediaParser()
            fails<ProtocolException> { parser.feed(bytes(raw)) }
            fails<ProtocolException> { parser.feed(byteArrayOf(0)) }
        }
    }
}
