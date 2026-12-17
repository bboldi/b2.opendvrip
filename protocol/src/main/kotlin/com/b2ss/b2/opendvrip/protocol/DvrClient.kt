package com.b2ss.b2.opendvrip.protocol

import com.google.gson.JsonObject
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

data class DvrConnection(
    val host: String,
    val port: Int = 34567,
    val connectTimeoutMillis: Int = 5_000,
    val readTimeoutMillis: Int = 5_000,
) {
    init {
        require(host.isNotBlank() && !host.any { it.isWhitespace() || it == '\u0000' } && "://" !in host) {
            "Enter a recorder host or IP address, without a URL scheme."
        }
        require(port in 1..65535) { "Recorder port must be between 1 and 65535." }
        require(connectTimeoutMillis in 1..60_000 && readTimeoutMillis in 1..60_000)
    }
}

data class LoginInfo(val session: Int, val channelCount: Int, val keepAliveSeconds: Int)
class AuthenticationException(val returnCode: Int) : IOException("Recorder rejected login (code $returnCode).")
class DvrCommandException(val command: Int, val returnCode: Int) : IOException("Recorder rejected command $command (code $returnCode).")

class DvrClient private constructor(
    private val connection: DvrConnection?,
    private var input: InputStream?,
    private var output: OutputStream?,
) : Closeable {
    constructor(connection: DvrConnection) : this(connection, null, null)
    constructor(input: InputStream, output: OutputStream) : this(null, input, output)

    private val exchangeLock = Any()
    private val stateLock = Any()
    private val closed = AtomicBoolean(false)
    @Volatile private var socket: Socket? = null
    @Volatile var loginInfo: LoginInfo? = null
        private set

    fun login(credentials: Credentials): LoginInfo = synchronized(exchangeLock) {
        ensureOpen()
        check(loginInfo == null) { "This client is already logged in." }
        try {
            connect()
            val body = JsonObject().apply {
                addProperty("EncryptType", "MD5")
                addProperty("LoginType", "DVRIP-Mobile")
                addProperty("PassWord", DvrPassword.transform(credentials.password))
                addProperty("UserName", credentials.username)
            }
            val payload = DvrJson.encodeLogin(body)
            DvrFraming.write(output!!, DvrPacket(0, 1000, payload))
            val packet = DvrFraming.read(input!!)
            validateControl(packet, 1001)
            val reply = DvrJson.decode(packet.payload)
            val result = DvrJson.integer(reply, "Ret")
            if (result != 100) throw AuthenticationException(result)
            val channels = DvrJson.integer(reply, "ChannelNum")
            val interval = DvrJson.integer(reply, "AliveInterval")
            if (channels !in 1..256 || interval !in 1..86_400) throw ProtocolException("Invalid recorder login capabilities.")
            synchronized(stateLock) {
                ensureOpen()
                LoginInfo(packet.session, channels, interval).also { loginInfo = it }
            }
        } catch (error: IOException) {
            closeAfterFailure()
            throw error
        }
    }

    fun request(command: Int, body: JsonObject, expectedReply: Int = command + 1): JsonObject = synchronized(exchangeLock) {
        ensureOpen()
        val info = checkNotNull(loginInfo) { "Log in before sending recorder commands." }
        require(command in 0..65535 && expectedReply in 0..65535)
        val payload = DvrJson.encode(body)
        try {
            DvrFraming.write(output!!, DvrPacket(info.session, command, payload))
            val packet = DvrFraming.read(input!!)
            validateControl(packet, expectedReply)
            if (packet.session != info.session) throw ProtocolException("Recorder replied with a different session.")
            val reply = DvrJson.decode(packet.payload)
            val result = DvrJson.integer(reply, "Ret")
            if (result != 100) throw DvrCommandException(command, result)
            ensureOpen()
            reply
        } catch (error: IOException) {
            closeAfterFailure()
            throw error
        }
    }

    /** Writes an operation whose reply is not mapped, then closes the connection.
     * A successful return confirms a local write only; callers must verify the device effect separately.
     */
    fun sendOnly(command: Int, body: JsonObject) = synchronized(exchangeLock) {
        ensureOpen()
        val info = checkNotNull(loginInfo) { "Log in before sending recorder commands." }
        require(command in 0..65535)
        val payload = DvrJson.encode(body)
        try {
            DvrFraming.write(output!!, DvrPacket(info.session, command, payload))
        } finally {
            // An unknown acknowledgement must never be mistaken for a later request's reply.
            closeAfterFailure()
        }
    }

    /** Keeps an unacknowledged start/stop pair on one session, including a stop attempt on cancellation. */
    fun sendPulse(command: Int, start: JsonObject, stop: JsonObject, durationMillis: Long = 100) = synchronized(exchangeLock) {
        ensureOpen()
        val info = checkNotNull(loginInfo) { "Log in before sending recorder commands." }
        require(command in 0..65535 && durationMillis in 0..1_000)
        val startPacket = DvrPacket(info.session, command, DvrJson.encode(start))
        val stopPacket = DvrPacket(info.session, command, DvrJson.encode(stop))
        if (Thread.currentThread().isInterrupted) throw IOException("Recorder pulse was cancelled before it started.")
        var failure: IOException? = null
        try {
            DvrFraming.write(output!!, startPacket)
            try { Thread.sleep(durationMillis) } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Recorder pulse was interrupted; a stop was attempted.", interrupted)
            }
        } catch (error: IOException) {
            failure = error
            throw error
        } finally {
            try {
                DvrFraming.write(output!!, stopPacket)
            } catch (error: IOException) {
                if (failure == null) throw error else failure.addSuppressed(error)
            } finally { closeAfterFailure() }
        }
    }

    private fun connect() {
        if (input != null) return
        val endpoint = checkNotNull(connection)
        val opened = Socket()
        socket = opened
        if (closed.get()) { opened.close(); ensureOpen() }
        opened.connect(InetSocketAddress(endpoint.host, endpoint.port), endpoint.connectTimeoutMillis)
        opened.soTimeout = endpoint.readTimeoutMillis
        opened.tcpNoDelay = true
        ensureOpen()
        input = opened.getInputStream()
        output = opened.getOutputStream()
    }

    private fun validateControl(packet: DvrPacket, expectedCommand: Int) {
        if (packet.command != expectedCommand) {
            throw ProtocolException("Unexpected recorder control reply: expected=$expectedCommand, command=${packet.command}, " +
                "version=${packet.version}, flags=${packet.flags}, bytes=${packet.payload.size}.")
        }
        // shortcut: control fragmentation is not mapped; reject it until capture-backed reassembly is implemented.
        if (packet.flags != 0) throw ProtocolException("Fragmented recorder control replies are not supported.")
    }

    private fun ensureOpen() {
        if (closed.get()) throw IOException("Recorder connection is closed.")
    }

    private fun closeAfterFailure() {
        try { close() } catch (_: IOException) { /* Preserve the original failure. */ }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(stateLock) { loginInfo = null }
        val currentSocket = socket
        if (currentSocket != null) {
            currentSocket.close()
        } else {
            try { input?.close() } finally { output?.close() }
        }
    }
}
