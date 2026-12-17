package com.b2ss.b2.opendvrip

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.b2ss.b2.opendvrip.protocol.AuthenticationException
import com.b2ss.b2.opendvrip.protocol.DvrCommandException
import com.b2ss.b2.opendvrip.protocol.MediaFrame
import com.b2ss.b2.opendvrip.protocol.MediaKind
import com.b2ss.b2.opendvrip.protocol.ProtocolException
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class RecorderVideoView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {
    private val main = Handler(Looper.getMainLooper())
    private var target: VideoTarget? = null
    private var status: (String) -> Unit = {}
    @Volatile private var generation = 0
    private var worker: Thread? = null
    @Volatile private var stream: RecorderStream? = null
    private val streamLock = Any()
    private val audioEnabled = AtomicBoolean(false)
    private val reset = AtomicBoolean(false)
    private val resumeClock = AtomicBoolean(false)
    @Volatile private var userPaused = false
    val isPlaybackPaused: Boolean get() = userPaused
    private val activeRenderer = AtomicReference<VideoRenderer?>()
    private var control = Executors.newSingleThreadExecutor()

    private var displayAspect = 4.0 / 3
    @Volatile private var lastRenderedAt = 0L
    @Volatile var playbackPosition: LocalDateTime? = null; private set
    private var stale = false
    private val freshness = object : Runnable {
        override fun run() {
            if (target == null) return
            if (target?.recording == null && lastRenderedAt > 0) {
                val missing = SystemClock.elapsedRealtime() - lastRenderedAt > 8_000
                if (missing != stale) { stale = missing; status(if (missing) "Picture unavailable · waiting for video" else "Live") }
            }
            main.postDelayed(this, 1000)
        }
    }

    init { holder.addCallback(this); keepScreenOn = true }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = fittedVideoSize(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec), displayAspect)
        setMeasuredDimension(size.first, size.second)
    }

    private fun aspect(token: Int, ratio: Double) {
        main.post {
            if (token == generation && ratio.isFinite() && ratio > 0 && kotlin.math.abs(displayAspect - ratio) > 0.0001) {
                displayAspect = ratio; requestLayout()
            }
        }
    }

    fun bind(target: VideoTarget, onStatus: (String) -> Unit) {
        status = onStatus
        if (this.target == target && worker != null) return
        cancelWorker()
        this.target = target
        userPaused = false
        lastRenderedAt = 0; stale = false; playbackPosition = target.recording?.start
        main.removeCallbacks(freshness); main.post(freshness)
        if (holder.surface.isValid) launch()
    }

    fun stop() { target = null; main.removeCallbacks(freshness); cancelWorker() }
    fun setAudioEnabled(value: Boolean) { audioEnabled.set(value); activeRenderer.get()?.pauseAudio(!value || userPaused) }
    fun pausePlayback(value: Boolean) = command(if (value) "Paused" else "Playing", value) { it.pause(value) }
    fun seekPlayback(time: LocalDateTime) = command("Playing from $time", false, true) { it.seek(time) }

    private fun command(message: String, paused: Boolean, discontinuity: Boolean = false, action: (RecorderStream) -> Unit) {
        val token = generation
        val captured = stream
        if (captured == null) { report(token, "Video is not connected"); return }
        if (control.isShutdown) return
        control.execute {
            try {
                if (generation != token || stream !== captured) return@execute
                action(captured)
                var renderer: VideoRenderer? = null
                synchronized(streamLock) {
                    if (generation == token && stream === captured) {
                        userPaused = paused
                        if (discontinuity) reset.set(true) else if (!paused) resumeClock.set(true)
                        renderer = activeRenderer.get()
                        report(token, message)
                    }
                }
                renderer?.pauseAudio(paused)
            }
            catch (error: Exception) { report(token, error.message ?: "Recorder command failed") }
        }
    }

    fun snapshot(done: (Result<Uri>) -> Unit) {
        val capturedChannel = (target?.channel ?: 0) + 1
        if (!holder.surface.isValid || width <= 0 || height <= 0) {
            done(Result.failure(IOException("Wait for a camera picture before saving")))
            return
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        PixelCopy.request(this, bitmap, { result ->
            if (result != PixelCopy.SUCCESS) {
                bitmap.recycle()
                done(Result.failure(IOException("The camera picture could not be captured")))
            } else Thread({
                val saved = runCatching {
                    val name = "Camera-$capturedChannel-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.jpg"
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/b2.opendvrip")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val resolver = context.contentResolver
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: throw IOException("Cannot create the saved picture")
                    try {
                        (resolver.openOutputStream(uri) ?: throw IOException("Cannot write the saved picture")).use {
                            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) { "Picture encoding failed" }
                        }
                        values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        check(resolver.update(uri, values, null, null) == 1)
                        uri
                    } catch (error: Exception) { resolver.delete(uri, null, null); throw error }
                }
                bitmap.recycle()
                main.post { done(saved) }
            }, "recorder-snapshot").start()
        }, main)
    }

    private fun launch() {
        val selected = target ?: return
        val token = ++generation
        val surface = holder.surface
        worker = Thread({
            val fallbackFps = if (selected.recording != null && !selected.recording.isPicture)
                runCatching { RecorderApi(selected.profile).videoFps(selected.channel, true) }.getOrNull() else null
            var failures = 0
            while (!Thread.currentThread().isInterrupted && generation == token) {
                val current = RecorderStream(selected)
                try {
                    report(token, if (failures == 0) "Connecting…" else "Reconnecting…")
                    synchronized(streamLock) {
                        if (generation != token) { current.close(); return@Thread }
                        stream = current
                    }
                    VideoRenderer(context, surface, selected.recording != null, fallbackFps, audioEnabled,
                        { aspect(token, it) }, {
                            if (generation == token) lastRenderedAt = SystemClock.elapsedRealtime()
                        }).use { renderer ->
                        synchronized(streamLock) {
                            if (generation != token || stream !== current) return@use
                            activeRenderer.set(renderer)
                        }
                        var received = false
                        try { current.read { frame ->
                            if (generation != token || Thread.currentThread().isInterrupted) return@read false
                            while (userPaused && generation == token) Thread.sleep(25)
                            if (generation != token) return@read false
                            if (resumeClock.getAndSet(false)) renderer.resumeTiming()
                            if (reset.getAndSet(false)) renderer.reset()
                            renderer.accept(frame)
                            if (selected.recording != null && frame.kind == MediaKind.VIDEO && frame.rawTimestamp != null) {
                                playbackPosition = runCatching { RecorderTime.decode(requireNotNull(frame.rawTimestamp)) }.getOrNull() ?: playbackPosition
                            }
                            if (!received && renderer.hasMedia) {
                                received = true; failures = 0
                                report(token, if (selected.recording?.isPicture == true) "Picture" else if (selected.recording == null) "Live"
                                    else if (renderer.estimatedTiming) "Playing · timing estimated from recorder settings" else "Playing")
                            }
                            !(selected.recording?.isPicture == true && frame.kind == MediaKind.PICTURE)
                        } } finally { activeRenderer.compareAndSet(renderer, null) }
                    }
                    if (selected.recording != null) report(token, if (selected.recording.isPicture) "Picture" else "Playback finished")
                    break
                } catch (error: Exception) {
                    if (generation != token || Thread.currentThread().isInterrupted) break
                    report(token, error.message ?: "Camera connection failed")
                    if (selected.recording != null || error is AuthenticationException || error is DvrCommandException || error is ProtocolException ||
                        error is IllegalArgumentException || error is UnsupportedOperationException) break
                    failures++
                    try { Thread.sleep(minOf(30_000L, 1000L shl minOf(failures, 5))) }
                    catch (_: InterruptedException) { break }
                } finally {
                    current.close()
                    synchronized(streamLock) { if (stream === current) stream = null }
                }
            }
        }, "recorder-camera-${selected.channel + 1}").apply { start() }
    }

    private fun report(token: Int, text: String) { main.post { if (generation == token) status(text) } }
    private fun cancelWorker() {
        val current = synchronized(streamLock) { generation++; stream.also { stream = null } }
        current?.close()
        worker?.interrupt()
        worker = null
        reset.set(false)
        resumeClock.set(false)
    }
    override fun surfaceCreated(holder: SurfaceHolder) { if (worker == null) launch() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) { cancelWorker() }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (control.isShutdown) control = Executors.newSingleThreadExecutor()
    }
    override fun onDetachedFromWindow() { stop(); control.shutdownNow(); super.onDetachedFromWindow() }
}

private class VideoRenderer(context: Context, private val surface: Surface, private val playback: Boolean, private val fallbackFps: Double?,
    private val audioEnabled: AtomicBoolean, private val onAspect: (Double) -> Unit,
    private val onRendered: () -> Unit) : Closeable {
    @Volatile private var codec: MediaCodec? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    @Volatile private var audio: AudioTrack? = null
    private val audioPaused = AtomicBoolean(false)
    private val manager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes).setOnAudioFocusChangeListener { if (it < 0) audioEnabled.set(false) }.build()
    private var focused = false
    private val outputInfo = MediaCodec.BufferInfo()
    private var fps: Double? = null
    private var frameIndex = 0L
    private var startNanos = 0L
    private var waitingForKeyframe = true
    @Volatile var hasMedia = false; private set
    private var sarWidth = 1
    private var sarHeight = 1
    var estimatedTiming = false; private set

    fun pauseAudio(value: Boolean) {
        audioPaused.set(value)
        if (value) {
            val current = audio
            try { current?.pause(); current?.flush() } catch (_: IllegalStateException) { }
        }
    }

    fun reset() {
        releaseCodec()
        audio?.pause(); audio?.flush()
        if (audioEnabled.get() && !audioPaused.get()) audio?.play()
        startNanos = 0; frameIndex = 0; waitingForKeyframe = true
    }

    fun resumeTiming() { startNanos = 0 }

    fun accept(frame: MediaFrame) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        if (!audioEnabled.get() && audio != null) releaseAudio()
        when (frame.kind) {
            MediaKind.AUDIO -> if (audioEnabled.get() && !audioPaused.get() && !waitingForKeyframe) playAudio(frame.payload)
            MediaKind.PICTURE -> picture(frame.payload)
            MediaKind.VIDEO -> video(frame)
        }
    }

    private fun video(frame: MediaFrame) {
        if (frame.codecByte == 3 || frame.codecByte == 0x13) {
            throw UnsupportedOperationException("This stream uses HEVC; H264 decoding is implemented in this build")
        }
        val units = H264.nalUnits(frame.payload)
        if (units.isEmpty()) throw IOException("Recorder sent video without H264 start codes")
        val nextSps = units.firstOrNull { it[0].toInt() and 31 == 7 } ?: sps
        val nextPps = units.firstOrNull { it[0].toInt() and 31 == 8 } ?: pps
        if (nextSps == null || nextPps == null) return
        if (codec == null || !nextSps.contentEquals(sps) || !nextPps.contentEquals(pps)) {
            releaseCodec()
            sps = nextSps; pps = nextPps
            waitingForKeyframe = true
        }
        if (waitingForKeyframe && !frame.keyFrame) return
        if (codec == null) {
            val parameters = H264.parameters(nextSps)
            sarWidth = parameters.sarWidth; sarHeight = parameters.sarHeight
            onAspect(parameters.displayAspect)
            fps = parameters.framesPerSecond ?: fallbackFps
            estimatedTiming = parameters.framesPerSecond == null
            require(!playback || fps != null) { "The recorder did not supply the frame rate needed for timed playback" }
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, parameters.width, parameters.height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(H264.annexB(nextSps)))
                setByteBuffer("csd-1", ByteBuffer.wrap(H264.annexB(nextPps)))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
            }
            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = decoder
            decoder.configure(format, surface, null, 0)
            decoder.setOnFrameRenderedListener({ _, _, _ ->
                if (codec === decoder) { hasMedia = true; onRendered() }
            }, Handler(Looper.getMainLooper()))
            decoder.start()
            decoder.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            sps = nextSps; pps = nextPps
            frameIndex = 0; startNanos = 0
        }
        waitingForKeyframe = false
        val current = checkNotNull(codec)
        if (startNanos == 0L) startNanos = System.nanoTime() -
            (if (playback && fps != null) (frameIndex * 1_000_000_000.0 / fps!!).toLong() else 0)
        val elapsedMicros = if (playback && fps != null) (frameIndex * 1_000_000.0 / fps!!).toLong()
            else (System.nanoTime() - startNanos) / 1000
        if (playback && fps != null) {
            val remaining = startNanos + elapsedMicros * 1000 - System.nanoTime()
            if (remaining > 0) Thread.sleep(remaining / 1_000_000, (remaining % 1_000_000).toInt())
        }
        val deadline = System.nanoTime() + 2_000_000_000
        var input = current.dequeueInputBuffer(10_000)
        while (input < 0) {
            drain()
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (System.nanoTime() > deadline) throw IOException("Android video decoder is not keeping up")
            input = current.dequeueInputBuffer(10_000)
        }
        val buffer = checkNotNull(current.getInputBuffer(input))
        buffer.clear()
        require(frame.payload.size <= buffer.remaining()) { "Video frame exceeds Android decoder capacity" }
        buffer.put(frame.payload)
        current.queueInputBuffer(input, 0, frame.payload.size, elapsedMicros, if (frame.keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        frameIndex++
        drain()
    }

    private fun picture(data: ByteArray) {
        releaseCodec()
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        require(options.outWidth in 1..8192 && options.outHeight in 1..8192) { "Recorder picture dimensions are invalid" }
        onAspect(options.outWidth.toDouble() / options.outHeight)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (options.outWidth / options.inSampleSize > 2048 || options.outHeight / options.inSampleSize > 2048) options.inSampleSize *= 2
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: throw IOException("Recorder picture could not be decoded")
        try {
            val canvas = surface.lockCanvas(null)
            try {
                canvas.drawColor(Color.BLACK)
                val scale = minOf(canvas.width.toFloat() / bitmap.width, canvas.height.toFloat() / bitmap.height)
                val width = bitmap.width * scale; val height = bitmap.height * scale
                val left = (canvas.width - width) / 2; val top = (canvas.height - height) / 2
                canvas.drawBitmap(bitmap, null, RectF(left, top, left + width, top + height), null)
                hasMedia = true; onRendered()
            } finally { surface.unlockCanvasAndPost(canvas) }
        } finally { bitmap.recycle() }
    }

    private fun drain() {
        val current = codec ?: return
        while (true) {
            val output = current.dequeueOutputBuffer(outputInfo, 0)
            if (output >= 0) current.releaseOutputBuffer(output, true)
            else if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = current.outputFormat
                fun value(key: String, fallback: Int) = if (format.containsKey(key)) format.getInteger(key) else fallback
                val width = value("crop-right", value("width", 1) - 1) - value("crop-left", 0) + 1
                val height = value("crop-bottom", value("height", 1) - 1) - value("crop-top", 0) + 1
                val sw = value("sar-width", sarWidth); val sh = value("sar-height", sarHeight)
                if (width > 0 && height > 0 && sw > 0 && sh > 0) onAspect(width.toDouble() * sw / (height.toDouble() * sh))
            } else if (output != MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) return
        }
    }

    private fun playAudio(data: ByteArray) {
        if (audio == null) {
            focused = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!focused) { audioEnabled.set(false); return }
            val minimum = AudioTrack.getMinBufferSize(8000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            require(minimum > 0) { "Android does not support the recorder audio format" }
            audio = AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(8000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(minimum, 8000)).setTransferMode(AudioTrack.MODE_STREAM).build().apply { play() }
        }
        if (audio!!.playState != AudioTrack.PLAYSTATE_PLAYING) audio!!.play()
        val pcm = G711.decode(data)
        var offset = 0
        while (offset < pcm.size && audioEnabled.get() && !audioPaused.get()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val written = audio!!.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
            if (written < 0) throw IOException("Android could not play camera audio")
            if (written == 0) Thread.sleep(5) else offset += written
        }
    }

    private fun releaseCodec() { codec?.let { try { it.stop() } finally { it.release() } }; codec = null }
    private fun releaseAudio() {
        audio?.let { try { it.pause(); it.flush() } finally { it.release() } }; audio = null
        if (focused) manager.abandonAudioFocusRequest(focus)
        focused = false
    }
    override fun close() { try { releaseCodec() } finally { releaseAudio() } }
}
