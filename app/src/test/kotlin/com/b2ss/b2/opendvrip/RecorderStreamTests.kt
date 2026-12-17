package com.b2ss.b2.opendvrip

import org.junit.Test
import com.b2ss.b2.opendvrip.protocol.DvrClient
import com.b2ss.b2.opendvrip.protocol.DvrFraming
import com.b2ss.b2.opendvrip.protocol.DvrPacket
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketAddress
import java.time.LocalDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Socket I/O is replaced at its boundary. The real claim/start/read/control lifecycle is exercised.
private val streamProfile = RecorderProfile("192.0.2.10", 34567, "admin", "synthetic")
private val mediaSession = 0x1234
private fun packet(command: Int, body: ByteArray, version: Int = 0): ByteArray = ByteArrayOutputStream().also {
    DvrFraming.write(it, DvrPacket(mediaSession, command, body, version = version))
}.toByteArray()
private val loginPacket = packet(1001, """{"Ret":100,"ChannelNum":8,"AliveInterval":20}""".toByteArray())
private val okPacket = packet(1411, """{"Ret":100}""".toByteArray())
private val claimPacket = packet(1414, """{"Ret":100}""".toByteArray())
private val mediaPacket = packet(1412, byteArrayOf(0, 0, 1, 0xfc.toByte(), 0, 0, 0, 0,
    0, 0, 0, 0, 4, 0, 0, 0, 0, 0, 1, 0x65), 1).also { it[2] = 1 }

private class FixtureSocket(private val input: InputStream) : Socket() {
    val output = ByteArrayOutputStream()
    @Volatile var wasClosed = false
    override fun connect(endpoint: SocketAddress, timeout: Int) = Unit
    override fun setSoTimeout(timeout: Int) = Unit
    override fun setTcpNoDelay(value: Boolean) = Unit
    override fun getInputStream(): InputStream = input
    override fun getOutputStream() = output
    override fun close() { wasClosed = true; input.close() }
}

private class BlockingAfterPrefix(prefix: ByteArray) : InputStream() {
    private val initial = ByteArrayInputStream(prefix)
    private val monitor = Object()
    val blocked = CountDownLatch(1)
    private var closed = false
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (initial.available() > 0) return initial.read(buffer, offset, length)
        blocked.countDown()
        synchronized(monitor) {
            while (!closed) monitor.wait()
        }
        throw IOException("Synthetic socket closed")
    }
    override fun close() { synchronized(monitor) { closed = true; monitor.notifyAll() } }
}

private fun control(output: ByteArrayOutputStream = ByteArrayOutputStream()) =
    DvrClient(ByteArrayInputStream(loginPacket + okPacket + okPacket), output)

private inline fun <reified T : Throwable> fails(block: () -> Unit): T {
    try { block() } catch (error: Throwable) { check(error is T); return error }
    error("Expected ${T::class.java.simpleName}")
}

class RecorderStreamTests {
    @Test
    fun `stream framing and connection lifecycle`() {
        val recording = Recording("synthetic.h264", 0, LocalDateTime.of(2026, 10, 23, 10, 0),
            LocalDateTime.of(2026, 10, 23, 11, 0), 2048)
        // Hardware download 1426 begins with a 1024-byte 264DV file header and four padding bytes before XM frames.
        val fileHeader = ByteArray(1028).apply { "264DV".toByteArray().copyInto(this) }
        val fileBytes = fileHeader + mediaPacket.copyOfRange(20, mediaPacket.size)
        for (boundary in listOf(1, 4, 5, 32, 1023, 1024, 1027, 1028, 1029)) {
            val claim = packet(1425, """{"Ret":100}""".toByteArray())
            val data = packet(1426, fileBytes.copyOfRange(0, boundary), 1) +
                packet(1426, fileBytes.copyOfRange(boundary, fileBytes.size), 1)
            val socket = FixtureSocket(ByteArrayInputStream(claim + data))
            val ok = packet(1421, """{"Ret":100}""".toByteArray())
            val control = DvrClient(ByteArrayInputStream(loginPacket + ok + ok), ByteArrayOutputStream())
            val stream = RecorderStream(VideoTarget(streamProfile, 0, recording = recording), download = true,
                control = control, createMedia = { socket })
            var frames = 0
            stream.read { frame -> check(frame.keyFrame); frames++; false }
            check(frames == 1 && socket.wasClosed)
        }
        for (selectedRecording in listOf(null, recording)) {
            val replyCommand = if (selectedRecording == null) 1411 else 1421
            val claimCommand = if (selectedRecording == null) 1414 else 1425
            val login = packet(1001, """{"Ret":100,"ChannelNum":8,"AliveInterval":20}""".toByteArray(), 1)
            val ok = packet(replyCommand, """{"Ret":100}""".toByteArray(), 1)
            val claim = packet(claimCommand, """{"Ret":100}""".toByteArray(), 1)
            val socket = FixtureSocket(ByteArrayInputStream(claim + mediaPacket))
            val control = DvrClient(ByteArrayInputStream(login + ok + ok), ByteArrayOutputStream())
            val stream = RecorderStream(VideoTarget(streamProfile, 0, recording = selectedRecording),
                control = control, createMedia = { socket })
            var received = false
            stream.read { frame ->
                check(frame.keyFrame && frame.payload.contentEquals(byteArrayOf(0, 0, 1, 0x65)))
                received = true
                false
            }
            check(received && socket.wasClosed)
        }
        run {
            val output = ByteArrayOutputStream()
            val stream = RecorderStream(VideoTarget(streamProfile, 0, recording = recording), control = control(output))
            fails<IOException> { stream.pause(true) }
            fails<IOException> { stream.seek(recording.start.plusMinutes(1)) }
            check(output.size() == 0) { "Early controls must not use an uninitialized session" }
            stream.close()
        }
        run {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val socket = FixtureSocket(ByteArrayInputStream(claimPacket + mediaPacket))
            val stream = RecorderStream(VideoTarget(streamProfile, 0), control = control(), createMedia = { socket })
            var failure: Throwable? = null
            val reader = thread {
                try { stream.read { entered.countDown(); check(release.await(2, TimeUnit.SECONDS)); false } }
                catch (error: Throwable) { failure = error }
            }
            try {
                check(entered.await(2, TimeUnit.SECONDS))
                stream.checkForStall(System.nanoTime() + TimeUnit.SECONDS.toNanos(31))
                check(!socket.wasClosed) { "Consumer backpressure must not be mistaken for a stalled network read" }
            } finally { release.countDown(); reader.join(2_000); stream.close() }
            check(!reader.isAlive && failure == null)
        }
        run {
            val input = BlockingAfterPrefix(claimPacket)
            val socket = FixtureSocket(input)
            val stream = RecorderStream(VideoTarget(streamProfile, 0), control = control(), createMedia = { socket })
            var failure: Throwable? = null
            val reader = thread { try { stream.read { true } } catch (error: Throwable) { failure = error } }
            try {
                check(input.blocked.await(2, TimeUnit.SECONDS))
                stream.checkForStall(System.nanoTime() + TimeUnit.SECONDS.toNanos(31))
                reader.join(2_000)
                check(!reader.isAlive && socket.wasClosed && failure is IOException)
            } finally { stream.close(); reader.join(2_000) }
        }
        run {
            val created = CountDownLatch(1)
            val release = CountDownLatch(1)
            val socket = FixtureSocket(ByteArrayInputStream(claimPacket))
            val stream = RecorderStream(VideoTarget(streamProfile, 0), control = control(), createMedia = {
                created.countDown(); check(release.await(2, TimeUnit.SECONDS)); socket
            })
            var failure: Throwable? = null
            val reader = thread { try { stream.read { true } } catch (error: Throwable) { failure = error } }
            try {
                check(created.await(2, TimeUnit.SECONDS))
                stream.close()
                release.countDown()
                reader.join(2_000)
                check(!reader.isAlive && socket.wasClosed && failure is IOException)
                check(socket.output.size() == 0) { "Cancellation during socket creation must not send Claim" }
            } finally { release.countDown(); stream.close(); reader.join(2_000) }
        }
    }
}
