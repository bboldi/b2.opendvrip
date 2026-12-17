package com.b2ss.b2.opendvrip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.b2ss.b2.opendvrip.protocol.DvrClient
import com.b2ss.b2.opendvrip.protocol.DvrFraming
import com.b2ss.b2.opendvrip.protocol.DvrJson
import com.b2ss.b2.opendvrip.protocol.DvrPacket
import com.b2ss.b2.opendvrip.protocol.MediaKind
import com.b2ss.b2.opendvrip.protocol.ProtocolException
import com.b2ss.b2.opendvrip.protocol.XmMediaParser
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Foreground talk session. Call run on a worker and close on release, disposal or lifecycle stop. */
internal class RecorderTalk(context: Context, private val profile: RecorderProfile) : Closeable {
    private val context = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val failure = AtomicReference<Exception?>()
    private val resourceLock = Any()
    private val control = DvrClient(profile.connection())
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private var microphone: AudioRecord? = null
    private var media: Socket? = null
    private var startMayHaveBeenSent = false
    @Volatile private var session = 0
    @Volatile private var lastSentNanos = System.nanoTime()

    /** Callbacks run on workers and must return promptly. A cancelled session returns normally. */
    fun run(onReady: () -> Unit = {}, onAudio: (ShortArray) -> Unit = {}) {
        check(running.compareAndSet(false, true)) { "Talk session can only run once" }
        var receiver: Thread? = null
        try {
            if (closed.get()) return
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Allow microphone access before talking to the recorder")
            }
            val login = control.login(profile.credentials())
            session = login.session
            val endpoint = profile.connection()
            val socket = Socket()
            synchronized(resourceLock) {
                if (closed.get()) { socket.close(); return }
                media = socket
            }
            checkOpen()
            socket.connect(InetSocketAddress(endpoint.host, endpoint.port), endpoint.connectTimeoutMillis)
            socket.soTimeout = endpoint.readTimeoutMillis
            socket.tcpNoDelay = true
            checkOpen()
            DvrFraming.write(socket.getOutputStream(), DvrPacket(session, 1434,
                DvrJson.encode(TalkProtocol.command(session, "Claim"))))
            val claim = DvrFraming.read(socket.getInputStream())
            if (claim.command != 1435 || claim.flags != 0 || claim.session != session) {
                throw ProtocolException("Unexpected recorder talk acknowledgement")
            }
            if (DvrJson.integer(DvrJson.decode(claim.payload), "Ret") != 100) {
                throw IOException("Recorder refused the talk connection")
            }
            synchronized(resourceLock) {
                checkOpen()
                startMayHaveBeenSent = true
            }
            checkOpen()
            control.request(1430, TalkProtocol.command(session, "Start"), 1431)
            checkOpen()
            socket.soTimeout = 0

            val audio = createMicrophone()
            synchronized(resourceLock) {
                if (closed.get()) { audio.release(); return }
                microphone = audio
                audio.startRecording()
                if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException("The microphone could not start")
                }
            }
            lastSentNanos = System.nanoTime()
            receiver = Thread({ receive(socket, onAudio) }, "recorder-talk-receive").apply {
                isDaemon = true
                start()
            }
            val interval = maxOf(1L, login.keepAliveSeconds.toLong() / 2)
            timer.scheduleAtFixedRate({
                try { control.request(1006, StreamCommands.keepAlive(session), 1007) }
                catch (error: Exception) { fail(error) }
            }, interval, interval, TimeUnit.SECONDS)
            // Java sockets have no write timeout. Closing a stalled socket releases a blocked send.
            timer.scheduleAtFixedRate({
                if (System.nanoTime() - lastSentNanos > TimeUnit.SECONDS.toNanos(10)) {
                    fail(IOException("Talk audio stopped reaching the recorder"))
                }
            }, 2, 2, TimeUnit.SECONDS)
            checkOpen()
            onReady()
            val samples = ShortArray(TalkProtocol.FRAME_SAMPLES)
            var offset = 0
            var sequence = 0
            val output = socket.getOutputStream()
            while (!closed.get()) {
                val count = audio.read(samples, offset, samples.size - offset, AudioRecord.READ_NON_BLOCKING)
                if (closed.get()) break
                if (count < 0) throw IOException("Microphone capture failed (code $count)")
                if (count == 0) { Thread.sleep(5); continue }
                offset += count
                if (offset == samples.size) {
                    DvrFraming.write(output, TalkProtocol.audioPacket(session, sequence++, samples))
                    lastSentNanos = System.nanoTime()
                    offset = 0
                }
            }
        } catch (error: Exception) {
            if (!closed.get()) failure.compareAndSet(null, error)
        } finally {
            close()
            try {
                synchronized(resourceLock) {
                    try { microphone?.release() }
                    finally { microphone = null }
                }
            } finally {
                // Runs on this worker, after capture has stopped. Never block UI while awaiting Stop.
                try {
                    if (startMayHaveBeenSent && control.loginInfo != null) {
                        control.request(1430, TalkProtocol.command(session, "Stop"), 1431)
                    }
                } catch (_: Exception) {
                    // Socket close still releases the session if the recorder no longer answers.
                } finally {
                    try { control.close() } catch (_: IOException) { }
                    try { receiver?.join(1000) }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                }
            }
        }
        failure.get()?.let { throw it }
    }

    private fun createMicrophone(): AudioRecord {
        val minimum = AudioRecord.getMinBufferSize(TalkProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) throw IOException("This phone does not support 8 kHz microphone capture")
        // Recheck immediately before the permission-protected API; permission may change while connecting.
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Microphone permission was removed")
        }
        val audio = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(TalkProtocol.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum * 2, TalkProtocol.FRAME_SAMPLES * 8))
            .build()
        if (audio.state != AudioRecord.STATE_INITIALIZED || audio.sampleRate != TalkProtocol.SAMPLE_RATE ||
            audio.channelCount != 1 || audio.audioFormat != AudioFormat.ENCODING_PCM_16BIT) {
            audio.release()
            throw IOException("The microphone did not provide the recorder's audio format")
        }
        return audio
    }

    private fun receive(socket: Socket, consume: (ShortArray) -> Unit) {
        try {
            val parser = XmMediaParser()
            while (!closed.get()) {
                val packet = DvrFraming.read(socket.getInputStream())
                if (packet.version != 1) throw ProtocolException("Unexpected packet on the talk connection")
                for (frame in parser.feed(packet.payload)) {
                    if (frame.kind != MediaKind.AUDIO) throw ProtocolException("Unexpected non-audio talk frame")
                    if (!closed.get()) consume(G711.decode(frame.payload))
                }
            }
        } catch (error: Exception) { fail(error) }
    }

    private fun checkOpen() {
        failure.get()?.let { throw it }
        if (closed.get()) throw IOException("Talk connection closed")
    }

    private fun fail(error: Exception) {
        if (!closed.get()) failure.compareAndSet(null, error)
        close()
    }

    /** Cancels capture and blocked media IO immediately; run's worker completes protocol cleanup. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        timer.shutdownNow()
        val socket: Socket?
        val closeControl: Boolean
        synchronized(resourceLock) {
            try { microphone?.stop() } catch (_: IllegalStateException) { }
            socket = media
            closeControl = !startMayHaveBeenSent
        }
        try { socket?.close() } catch (_: IOException) { }
        if (closeControl) try { control.close() } catch (_: IOException) { }
    }
}
