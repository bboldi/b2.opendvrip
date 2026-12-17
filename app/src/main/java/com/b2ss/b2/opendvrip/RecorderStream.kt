package com.b2ss.b2.opendvrip

import com.google.gson.JsonObject
import com.b2ss.b2.opendvrip.protocol.DvrClient
import com.b2ss.b2.opendvrip.protocol.DvrFraming
import com.b2ss.b2.opendvrip.protocol.DvrJson
import com.b2ss.b2.opendvrip.protocol.DvrPacket
import com.b2ss.b2.opendvrip.protocol.MediaFrame
import com.b2ss.b2.opendvrip.protocol.ProtocolException
import com.b2ss.b2.opendvrip.protocol.XmMediaParser
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class VideoTarget(val profile: RecorderProfile, val channel: Int,
    val mainStream: Boolean = false, val recording: Recording? = null)

internal object StreamCommands {
    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    fun session(value: Int) = "0x" + Integer.toUnsignedString(value, 16)
    fun keepAlive(value: Int) = JsonObject().apply {
        addProperty("Name", "KeepAlive")
        val hex = Integer.toUnsignedString(value, 16)
        addProperty("session_id", "0x" + if (hex.length <= 3) hex.padStart(8, '0') else "0000$hex")
    }
    fun live(session: Int, channel: Int, main: Boolean, action: String) = named(session, "OPMonitor", JsonObject().apply {
        addProperty("Action", action)
        add("Parameter", JsonObject().apply {
            addProperty("Channel", channel)
            addProperty("CombinMode", "NONE")
            addProperty("StreamType", if (main) "Main" else "Extra1")
            addProperty("TransMode", "TCP")
        })
    })
    fun playback(session: Int, recording: Recording, action: String, start: LocalDateTime = recording.start) =
        named(session, "OPPlayBack", JsonObject().apply {
            addProperty("Action", action)
            addProperty("StartTime", dateFormat.format(start))
            addProperty("EndTime", dateFormat.format(recording.end))
            add("Parameter", JsonObject().apply {
                addProperty("FileName", recording.fileName)
                addProperty("PlayMode", "ByName")
                addProperty("TransMode", "TCP")
                addProperty("Value", recording.channel)
            })
        })
    private fun named(session: Int, name: String, value: JsonObject) = JsonObject().apply {
        addProperty("Name", name)
        addProperty("SessionID", StreamCommands.session(session))
        add(name, value)
    }
}

/** One authenticated control connection and one claimed media connection. */
internal class RecorderStream(
    private val target: VideoTarget,
    private val download: Boolean = false,
    private val control: DvrClient = DvrClient(target.profile.connection()),
    private val createMedia: () -> Socket = { Socket() },
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val mediaLock = Any()
    @Volatile private var media: Socket? = null
    @Volatile private var failure: Exception? = null
    @Volatile private var readStartedNanos = System.nanoTime()
    @Volatile private var readingMedia = false
    @Volatile private var ready = false
    @Volatile private var paused = false
    @Volatile private var session = 0

    /** Return false from the consumer only when its requested time range is complete. */
    fun read(consume: (MediaFrame) -> Boolean) {
        try {
            checkOpen()
            val login = control.login(target.profile.credentials())
            require(target.channel in 0 until login.channelCount) { "This recorder does not have that camera" }
            session = login.session
            val endpoint = target.profile.connection()
            val socket = createMedia()
            synchronized(mediaLock) {
                if (closed.get()) {
                    socket.close()
                    throw IOException("Video connection closed")
                }
                media = socket
            }
            checkOpen()
            socket.connect(InetSocketAddress(endpoint.host, endpoint.port), endpoint.connectTimeoutMillis)
            socket.soTimeout = endpoint.readTimeoutMillis
            socket.tcpNoDelay = true
            checkOpen()
            val recording = target.recording
            val claim = if (recording == null) StreamCommands.live(session, target.channel, target.mainStream, "Claim")
                else StreamCommands.playback(session, recording, "Claim")
            val claimCommand = if (recording == null) 1413 else 1424
            DvrFraming.write(socket.getOutputStream(), DvrPacket(session, claimCommand, DvrJson.encode(claim)))
            val reply = DvrFraming.read(socket.getInputStream())
            if (reply.command != claimCommand + 1 || reply.flags != 0 || reply.session != session) {
                throw ProtocolException("Unexpected video connection acknowledgement")
            }
            if (DvrJson.integer(DvrJson.decode(reply.payload), "Ret") != 100) {
                throw IOException("Recorder refused the video connection")
            }
            if (recording == null) control.request(1410, StreamCommands.live(session, target.channel, target.mainStream, "Start"), 1411)
            else control.request(1420, StreamCommands.playback(session, recording, if (download) "DownloadStart" else "Start"), 1421)
            checkOpen()
            ready = true
            // A watchdog closes stalled sockets without losing partially read packet headers.
            socket.soTimeout = 0
            val interval = maxOf(1L, login.keepAliveSeconds.toLong() / 2)
            timer.scheduleAtFixedRate({
                try { control.request(1006, StreamCommands.keepAlive(session), 1007) }
                catch (error: Exception) { fail(error) }
            }, interval, interval, TimeUnit.SECONDS)
            timer.scheduleAtFixedRate({ checkForStall() }, 5, 5, TimeUnit.SECONDS)
            val parser = XmMediaParser(allowFileHeader = download)
            while (!closed.get()) {
                readStartedNanos = System.nanoTime()
                readingMedia = true
                val packet = try { DvrFraming.read(socket.getInputStream()) } finally { readingMedia = false }
                if (packet.version != 1) throw ProtocolException("Unexpected packet on the video connection")
                for (frame in parser.feed(packet.payload)) {
                    if (!consume(frame)) {
                        stopCommand()
                        return
                    }
                }
            }
            checkOpen()
        } catch (error: Exception) {
            throw failure ?: error
        } finally { close() }
    }

    fun pause(value: Boolean) {
        checkReady()
        val recording = requireNotNull(target.recording) { "Pause is available during playback" }
        control.request(1420, StreamCommands.playback(session, recording, if (value) "Pause" else "Continue"), 1421)
        paused = value
        readStartedNanos = System.nanoTime()
    }

    fun seek(time: LocalDateTime) {
        checkReady()
        val recording = requireNotNull(target.recording)
        require(!time.isBefore(recording.start) && time.isBefore(recording.end)) { "Choose a time inside this recording" }
        require(time.toLocalDate() == recording.start.toLocalDate()) { "Seeking across midnight has not been verified for this recorder" }
        pause(true)
        Thread.sleep(30)
        control.request(1420, StreamCommands.playback(session, recording, "Locate", time), 1421)
        control.request(1420, StreamCommands.playback(session, recording, "Continue", time), 1421)
        paused = false
        readStartedNanos = System.nanoTime()
    }

    private fun stopCommand() {
        val recording = target.recording
        if (recording == null) control.request(1410, StreamCommands.live(session, target.channel, target.mainStream, "Stop"), 1411)
        else control.request(1420, StreamCommands.playback(session, recording, if (download) "DownloadStop" else "Stop"), 1421)
    }

    private fun checkOpen() {
        failure?.let { throw it }
        if (closed.get()) throw IOException("Video connection closed")
    }

    private fun checkReady() {
        checkOpen()
        if (!ready) throw IOException("Video connection is not ready for playback controls")
    }

    internal fun checkForStall(nowNanos: Long = System.nanoTime()) {
        // Consumer pacing, decoder work and disk backpressure are not network stalls.
        if (!paused && readingMedia && nowNanos - readStartedNanos > TimeUnit.SECONDS.toNanos(30)) {
            fail(IOException("Recorder stopped sending video"))
        }
    }

    private fun fail(error: Exception) { failure = error; close() }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        ready = false
        timer.shutdownNow()
        val socket = synchronized(mediaLock) { media.also { media = null } }
        try { socket?.close() } finally { control.close() }
    }
}
