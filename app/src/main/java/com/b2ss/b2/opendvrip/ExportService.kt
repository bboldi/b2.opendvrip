package com.b2ss.b2.opendvrip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import com.b2ss.b2.opendvrip.protocol.MediaKind
import com.b2ss.b2.opendvrip.protocol.AuthenticationException
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class ExportState(val running: Boolean = false, val progress: Int = 0, val message: String = "", val uri: Uri? = null, val live: Boolean = false)
data class ExportedVideo(val uri: Uri, val title: String)

object Exports {
    internal const val DIRECTORY = "Movies/b2.opendvrip/"
    private const val PICTURE_DIRECTORY = "Pictures/b2.opendvrip/"
    fun list(context: Context) = listOwned(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, DIRECTORY)
    fun listPictures(context: Context) = listOwned(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, PICTURE_DIRECTORY)
    private fun listOwned(context: Context, collection: Uri, directory: String): List<ExportedVideo> {
        return context.contentResolver.query(collection,
            arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME),
            "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.Video.Media.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.Video.Media.IS_PENDING} = 0",
            arrayOf(directory, context.packageName), "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(ExportedVideo(ContentUris.withAppendedId(collection, cursor.getLong(0)), cursor.getString(1)))
            }
        } ?: emptyList()
    }
    fun delete(context: Context, uri: Uri) {
        require(uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) { "Select a saved recorder file" }
        val owned = context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use {
            it.moveToFirst() && it.getString(0) == context.packageName &&
                it.getString(1) in setOf(DIRECTORY, PICTURE_DIRECTORY) && it.getInt(2) == 0
        } ?: false
        require(owned) { "Only this app's saved recorder files can be removed" }
        if (context.contentResolver.delete(uri, null, null) != 1) throw IOException("The saved file could not be removed")
    }
}

class ExportService : Service() {
    private val cancelled = AtomicBoolean(false)
    private val finishRequested = AtomicBoolean(false)
    private val completion = ExportGate()
    private var live = false
    private var worker: Thread? = null
    @Volatile private var stream: RecorderStream? = null
    private val wakeLock = AtomicReference<PowerManager.WakeLock?>()
    private var lastNotification = 0L
    private var pending: Uri? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Video exports", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) {
            cancelWork("Export cancelled")
            return START_NOT_STICKY
        }
        if (intent?.action == FINISH) {
            if (live) { finishRequested.set(true); runCatching { stream?.close() } }
            return START_NOT_STICKY
        }
        // Consume even rejected/busy requests so their credentials do not remain in the handoff map.
        val profile = profileRequests.consume(intent?.getStringExtra(PROFILE_REQUEST))
        if (worker != null) return START_NOT_STICKY
        if (profile == null) {
            state = ExportState(message = "This export request expired. Start it again from the app.")
            stopSelf(startId); return START_NOT_STICKY
        }
        live = intent?.getBooleanExtra("live", false) == true
        val channel = intent?.getIntExtra("channel", -1) ?: -1
        val from = if (live) LocalDateTime.of(2000, 1, 1, 0, 0) else runCatching { LocalDateTime.parse(intent?.getStringExtra("from")) }.getOrNull()
        val to = if (live) LocalDateTime.of(2063, 12, 31, 23, 59, 59) else runCatching { LocalDateTime.parse(intent?.getStringExtra("to")) }.getOrNull()
        if (channel < 0 || from == null || to == null || !from.isBefore(to)) {
            state = ExportState(message = "Choose a camera and a valid time range")
            stopSelf(startId); return START_NOT_STICKY
        }
        state = ExportState(true, 0, if (live) "Starting live recording…" else "Finding recordings…", live = live)
        startForeground(NOTIFICATION, notification(state), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        wakeLock.set(getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:video-export").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) })
        worker = Thread({ export(profile, channel, from, to, startId) }, "recorder-export").apply { start() }
        return START_NOT_STICKY
    }

    private fun export(profile: RecorderProfile, channel: Int, from: LocalDateTime, to: LocalDateTime, startId: Int) {
        val token = UUID.randomUUID().toString()
        val frames = File(cacheDir, "recorder-export-$token.frames")
        val audio = File(cacheDir, "recorder-export-$token.aacframes")
        try {
            recoverInterruptedExport()
            val api = RecorderApi(profile)
            val files = if (live) emptyList() else api.searchRecordings(channel, from, to)
            require(live || files.isNotEmpty()) { "No recordings were found in this range" }
            checkCancelled()
            val fromUs = RecorderTime.micros(from)
            val toUs = RecorderTime.micros(to)
            val configuredFps = runCatching { api.videoFps(channel, true) }.getOrNull()
            var incomplete = !live && files.first().start.isAfter(from)
            var timingEstimated = false
            var readFailure: IOException? = null
            val clip = ClipSpool(frames, fromUs, toUs)
            clip.use {
                if (live) incomplete = captureLive(profile, channel, clip, configuredFps) { timingEstimated = true }
                var previousEnd: LocalDateTime? = null
                for ((index, recording) in files.withIndex()) {
                    checkCancelled()
                    if (previousEnd != null && recording.start.isAfter(previousEnd)) incomplete = true
                    previousEnd = maxOf(previousEnd ?: recording.end, recording.end)
                    update(0, "Reading recording ${index + 1} of ${files.size}…")
                    val current = RecorderStream(VideoTarget(profile, channel, true, recording), download = true)
                    stream = current
                    if (cancelled.get()) { current.close(); checkCancelled() }
                    var initialized = false
                    var fileEndSeen = false
                    val fileEndUs = RecorderTime.micros(minOf(recording.end, to))
                    try {
                        current.read { frame ->
                            checkCancelled()
                            if (!initialized) {
                                if (frame.kind != MediaKind.VIDEO || !frame.keyFrame) return@read true
                                val sps = H264.nalUnits(frame.payload).firstOrNull { it[0].toInt() and 31 == 7 }
                                val verifiedFps = sps?.let { H264.parameters(it).framesPerSecond }
                                val fps = verifiedFps ?: configuredFps
                                    ?: throw IOException("The recorder did not supply the frame rate needed for a timed export")
                                if (verifiedFps == null) timingEstimated = true
                                clip.beginFile(fps)
                                initialized = true
                            }
                            val keepReading = clip.accept(frame)
                            val last = clip.lastTimeUs
                            if (last != null) update(((last - fromUs) * 85 / (toUs - fromUs)).toInt().coerceIn(0, 85), "Downloading video…")
                            val dated = frame.rawTimestamp?.let { RecorderTime.micros(RecorderTime.decode(it)) }
                            if (dated != null && dated >= fileEndUs) fileEndSeen = true
                            keepReading && !fileEndSeen
                        }
                    } catch (error: IOException) {
                        checkCancelled()
                        if (error is AuthenticationException) throw error
                        readFailure = error
                        // No verified wire completion marker exists; an EOF can only produce a labelled partial clip.
                        if (!clip.reachedEnd && !fileEndSeen) incomplete = true
                    } finally { current.close(); stream = null }
                    if (clip.reachedEnd) break
                }
            }
            checkCancelled()
            if (clip.videoFrames == 0L) throw IOException("No video was saved. ${readFailure?.message ?: "The recorder returned no video in the selected time range."}", readFailure)
            if ((!live && !clip.reachedEnd) || clip.hasGaps) incomplete = true
            val first = RecorderTime.fromMicros(checkNotNull(clip.firstTimeUs))
            val last = RecorderTime.fromMicros(checkNotNull(clip.lastTimeUs))
            val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            val title = "Camera-${channel + 1}_${first.format(stamp)}_${last.format(stamp)}${if (incomplete) "_PARTIAL" else ""}.mp4"
            update(90, "Preparing playable MP4…")
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, title)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Exports.DIRECTORY)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("The phone could not create the video file")
            pending = uri
            check(getSharedPreferences("export-recovery", MODE_PRIVATE).edit().putString("pending", uri.toString()).commit()) {
                "Cannot track the pending video safely"
            }
            val hadAudio = (contentResolver.openFileDescriptor(uri, "rw") ?: throw IOException("Cannot open the video file")).use {
                Mp4Export.write(frames, audio, it.fileDescriptor) { cancelled.get() }
            }
            checkCancelled()
            if (!completion.claimCommit()) throw InterruptedException("Export cancelled")
            values.clear(); values.put(MediaStore.Video.Media.IS_PENDING, 0)
            check(contentResolver.update(uri, values, null, null) == 1) { "Could not publish the saved clip" }
            pending = null
            getSharedPreferences("export-recovery", MODE_PRIVATE).edit().remove("pending").commit()
            val range = "$first to $last (recorder time)"
            val message = (if (incomplete) "Partial clip saved: $range. The full requested range was not verified."
                else "Saved: $range.${if (hadAudio) " Audio converted to AAC." else ""}") +
                if (timingEstimated) " Frame timing estimated from recorder settings." else ""
            state = ExportState(false, 100, message, uri)
        } catch (error: Exception) {
            state = ExportState(message = if (cancelled.get() || error is InterruptedException) "Export cancelled"
                else error.message ?: "Export failed; no complete video was saved")
        } finally {
            stream?.close(); stream = null
            pending?.let { runCatching { contentResolver.delete(it, null, null) } }; pending = null
            getSharedPreferences("export-recovery", MODE_PRIVATE).edit().remove("pending").commit()
            frames.delete(); audio.delete()
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (!cancelled.get()) getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(state))
            stopSelf(startId)
        }
    }

    private fun recoverInterruptedExport() {
        val preferences = getSharedPreferences("export-recovery", MODE_PRIVATE)
        preferences.getString("pending", null)?.let { saved ->
            val uri = Uri.parse(saved)
            if (uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) {
                contentResolver.query(uri, arrayOf(MediaStore.Video.Media.IS_PENDING,
                    MediaStore.Video.Media.OWNER_PACKAGE_NAME, MediaStore.Video.Media.RELATIVE_PATH), null, null, null)?.use { row ->
                    if (row.moveToFirst() && row.getInt(0) == 1 && row.getString(1) == packageName && row.getString(2) == Exports.DIRECTORY) {
                        contentResolver.delete(uri, null, null)
                    }
                }
            }
            preferences.edit().remove("pending").commit()
        }
        cacheDir.listFiles()?.filter { it.name.startsWith("recorder-export-") &&
            (it.name.endsWith(".frames") || it.name.endsWith(".aacframes")) }?.forEach { it.delete() }
    }

    private fun captureLive(profile: RecorderProfile, channel: Int, clip: ClipSpool, configuredFps: Double?, onEstimatedTiming: () -> Unit): Boolean {
        val current = RecorderStream(VideoTarget(profile, channel, true))
        stream = current
        if (cancelled.get() || finishRequested.get()) current.close()
        var initialized = false
        return try {
            current.read { frame ->
                checkCancelled()
                if (finishRequested.get()) return@read false
                if (!initialized) {
                    if (frame.kind != MediaKind.VIDEO || !frame.keyFrame) return@read true
                    val sps = H264.nalUnits(frame.payload).firstOrNull { it[0].toInt() and 31 == 7 }
                    val verifiedFps = sps?.let { H264.parameters(it).framesPerSecond }
                    val fps = verifiedFps ?: configuredFps
                        ?: throw IOException("The recorder did not supply its video frame rate")
                    if (verifiedFps == null) onEstimatedTiming()
                    clip.beginFile(fps); initialized = true
                }
                val result = clip.accept(frame)
                update(0, "Recording camera ${channel + 1} · tap Finish to save")
                result
            }
            false
        } catch (error: IOException) {
            checkCancelled()
            !finishRequested.get()
        } finally { current.close(); stream = null }
    }

    private fun update(progress: Int, message: String) {
        state = ExportState(true, progress, message, live = live && !finishRequested.get())
        val now = System.nanoTime()
        if (now - lastNotification > 500_000_000L) {
            lastNotification = now
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(state))
        }
    }
    private fun notification(value: ExportState): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent().setClassName(this, "$packageName.MainActivity"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_recorder).setContentTitle(getString(R.string.app_name))
            .setContentText(value.message).setStyle(Notification.BigTextStyle().bigText(value.message))
            .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(value.running).apply {
                if (value.running) {
                    setProgress(100, value.progress, value.progress == 0)
                    val stop = PendingIntent.getService(this@ExportService, 1,
                        Intent(this@ExportService, ExportService::class.java).setAction(CANCEL),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    addAction(Notification.Action.Builder(null, "Cancel", stop).build())
                    if (value.live) {
                        val finish = PendingIntent.getService(this@ExportService, 2,
                            Intent(this@ExportService, ExportService::class.java).setAction(FINISH),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                        addAction(Notification.Action.Builder(null, "Finish", finish).build())
                    }
                } else setAutoCancel(true)
            }.build()
    }
    private fun checkCancelled() { if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException() }
    private fun cancelWork(message: String) {
        if (!completion.cancel()) return
        cancelled.set(true)
        runCatching { stream?.close() }; worker?.interrupt()
        state = ExportState(message = message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        try { cancelWork("Android stopped the export at its background time limit") } finally { stopSelf() }
    }
    override fun onDestroy() {
        if (completion.cancelForShutdown()) {
            cancelled.set(true)
            runCatching { stream?.close() }; worker?.interrupt()
        }
        releaseWakeLock()
        super.onDestroy()
    }
    private fun releaseWakeLock() { wakeLock.getAndSet(null)?.let { if (it.isHeld) it.release() } }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "video-exports"
        private const val NOTIFICATION = 101
        private const val CANCEL = "com.b2ss.b2.opendvrip.CANCEL_EXPORT"
        private const val FINISH = "com.b2ss.b2.opendvrip.FINISH_LIVE_RECORDING"
        private const val PROFILE_REQUEST = "profile_request"
        private val profileRequests = ExportProfileRequests()
        @Volatile var state = ExportState(); private set
        fun start(context: Context, channel: Int, from: LocalDateTime, to: LocalDateTime, profile: RecorderProfile) {
            require(from.isBefore(to)) { "The end time must be after the start time" }
            startCaptured(context, profile, Intent(context, ExportService::class.java).putExtra("channel", channel)
                .putExtra("from", from.toString()).putExtra("to", to.toString()))
        }
        fun cancel(context: Context) { context.startService(Intent(context, ExportService::class.java).setAction(CANCEL)) }
        fun startLive(context: Context, channel: Int, profile: RecorderProfile) {
            startCaptured(context, profile, Intent(context, ExportService::class.java).putExtra("channel", channel).putExtra("live", true))
        }
        private fun startCaptured(context: Context, profile: RecorderProfile, intent: Intent) {
            val token = profileRequests.issue(profile)
            try { context.startForegroundService(intent.putExtra(PROFILE_REQUEST, token)) }
            catch (error: Exception) { profileRequests.discard(token); throw error }
        }
        fun finishLive(context: Context) { context.startService(Intent(context, ExportService::class.java).setAction(FINISH)) }
    }
}
