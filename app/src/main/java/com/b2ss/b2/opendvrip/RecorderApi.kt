package com.b2ss.b2.opendvrip

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.b2ss.b2.opendvrip.protocol.DvrClient
import com.b2ss.b2.opendvrip.protocol.LoginInfo
import com.b2ss.b2.opendvrip.protocol.ProtocolException
import java.io.IOException
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

/** Blocking direct-LAN operations. Call from an executor, never the Android main thread. */
class RecorderApi internal constructor(
    private val profile: RecorderProfile,
    private val openClient: () -> DvrClient,
) {
    constructor(profile: RecorderProfile) : this(profile, { DvrClient(profile.connection()) })

    private val activeClients = mutableSetOf<DvrClient>()
    private var cancelled = false

    /** Closing the socket also interrupts a request blocked inside a recorder read. */
    fun cancel() {
        val clients = synchronized(activeClients) {
            cancelled = true
            activeClients.toList()
        }
        clients.forEach { runCatching { it.close() } }
    }

    fun connect(): LoginInfo = authenticated { _, info -> info }

    fun searchRecordings(channel: Int, from: LocalDateTime, to: LocalDateTime): List<Recording> =
        searchFiles(channel, from, to, pictures = false)

    fun searchSnapshots(channel: Int, from: LocalDateTime, to: LocalDateTime): List<Recording> =
        searchFiles(channel, from, to, pictures = true)

    private fun searchFiles(channel: Int, from: LocalDateTime, to: LocalDateTime, pictures: Boolean): List<Recording> {
        require(channel in 0..255) { "Choose a valid recorder channel." }
        val begin = from.withNano(0)
        val end = to.withNano(0)
        require(begin.isBefore(end) && begin.year in 0..9999 && end.year in 0..9999) {
            "Choose a recording start time before its end time, using recorder local time."
        }
        return authenticated { client, info ->
            validateChannel(channel, info)
            val recordings = linkedMapOf<Triple<String, LocalDateTime, LocalDateTime>, Recording>()
            var cursor = begin
            var pages = 0
            while (true) {
                if (Thread.currentThread().isInterrupted) throw IOException("Recording search cancelled")
                if (++pages > 256) throw ProtocolException("Recording search is too large; choose a shorter time range.")
                val body = named("OPFileQuery", info.session).apply {
                    add("OPFileQuery", JsonObject().apply {
                        addProperty("BeginTime", cursor.format(RECORDER_TIME))
                        addProperty("EndTime", end.format(RECORDER_TIME))
                        addProperty("Channel", channel)
                        addProperty("DriverTypeMask", "0x0000FFFF")
                        addProperty("Event", "*")
                        addProperty("Type", if (pictures) "jpg" else "h264")
                    })
                }
                val page = parseRecordingPage(client.request(1440, body, 1441), channel, pictures)
                for (recording in page) {
                    recordings[Triple(recording.fileName, recording.start, recording.end)] = recording
                    if (recordings.size > 16_384) throw ProtocolException("Recording search is too large; choose a shorter time range.")
                }
                if (page.size < 64) break
                // Inclusive pages can overlap at the previous end time.
                val next = page.last().end
                if (!next.isAfter(cursor) || next.isAfter(end)) {
                    throw ProtocolException("Recorder search could not finish paging; choose a shorter time range.")
                }
                cursor = next
            }
            recordings.values.sortedWith(compareBy<Recording> { it.start }.thenBy { it.fileName })
        }
    }

    fun readClock(): LocalDateTime = authenticated { client, info ->
        val reply = client.request(1452, named("OPTimeQuery", info.session), 1453)
        val value = reply.get("OPTimeQuery") ?: throw ProtocolException("Recorder clock response has an unsupported shape.")
        try { recordingDate(value) } catch (_: ProtocolException) {
            throw ProtocolException("Recorder returned an invalid clock value.")
        }
    }

    fun setClock(time: LocalDateTime) {
        require(time.year in 0..9999) { "Choose a four-digit recorder year." }
        val requested = time.withNano(0)
        val started = System.nanoTime()
        try {
            authenticated { client, info ->
                val value = "${requested.year}-${requested.monthValue}-${requested.dayOfMonth} " +
                    "${requested.hour}:${requested.minute}:${requested.second}"
                client.sendOnly(1450, named("OPTimeSetting", info.session).apply { addProperty("OPTimeSetting", value) })
            }
            val actual = readClock()
            val elapsedSeconds = kotlin.math.ceil((System.nanoTime() - started).toDouble() / 1_000_000_000).toLong()
            val difference = Duration.between(requested, actual).seconds
            if (difference < -2 || difference > elapsedSeconds + 2) {
                throw IOException("Recorder returned a different clock value.")
            }
        } catch (error: IOException) {
            throw IOException("The clock change could not be verified. Read the recorder clock before retrying.", error)
        }
    }

    fun loadSettings(kind: SettingsKind, channel: Int): SettingsSnapshot {
        require(channel in 0..255) { "Choose a valid recorder channel." }
        return authenticated { client, info -> loadSettings(client, info, kind, channel) }
    }

    internal fun readMotionLayout(channel: Int): MotionLayout? = authenticated { client, info ->
        validateChannel(channel, info)
        val reply = client.request(1360, named("MotionArea", info.session), 1361)
        motionLayout(reply.get("MotionArea"), channel)
    }

    fun videoFps(channel: Int, mainStream: Boolean): Double? {
        val settings = loadSettings(SettingsKind.VIDEO, channel).value.asJsonObject
        val format = settings.get(if (mainStream) "MainFormat" else "ExtraFormat")
        val video = format?.takeIf { it.isJsonObject }?.asJsonObject?.get("Video")
        val fps = video?.takeIf { it.isJsonObject }?.asJsonObject?.get("FPS")
        if (fps == null || !fps.isJsonPrimitive || !fps.asJsonPrimitive.isNumber) return null
        return try { fps.asBigDecimal.intValueExact().takeIf { it > 0 }?.toDouble() }
        catch (_: ArithmeticException) { null } catch (_: NumberFormatException) { null }
    }

    /** Send a 100 ms PTZ pulse. The recorder does not confirm physical movement. */
    fun ptzPulse(channel: Int, command: PtzCommand, speed: Int = 4) {
        require(channel in 0..255 && speed >= 0) { "Choose a valid channel and nonnegative PTZ speed." }
        authenticated { client, info ->
            validateChannel(channel, info)
            fun body(preset: Int) = named("OPPTZControl", info.session).apply {
                add("OPPTZControl", JsonObject().apply {
                    addProperty("Command", command.wireName)
                    add("Parameter", JsonObject().apply {
                        add("AUX", JsonObject().apply { addProperty("Number", 0); addProperty("Status", "On") })
                        addProperty("Channel", channel); addProperty("MenuOpts", "Enter"); addProperty("Pattern", "Start")
                        addProperty("Preset", preset); addProperty("Step", speed); addProperty("Tour", 0)
                    })
                })
            }
            client.sendPulse(1400, body(65535), body(-1))
        }
    }

    /** Returns only after readback matches. A send or reconnect failure leaves the result unconfirmed. */
    fun saveSettings(snapshot: SettingsSnapshot, edited: JsonElement) {
        require(snapshot.kind.writable) { "This recorder setting is read-only." }
        require(snapshot.channel in 0..255 && snapshot.name == settingsName(snapshot.kind, snapshot.channel)) {
            "Reload these settings before saving."
        }
        val desired = mergePreservingFields(snapshot.value, edited)
        requireKnownChanges(snapshot.kind, snapshot.value, desired)
        validateSettings(snapshot.kind, desired)
        val changed = authenticated { client, info ->
            val current = loadSettings(client, info, snapshot.kind, snapshot.channel)
            if (current.value != snapshot.value) throw IOException("Recorder settings changed; reload them before saving.")
            if (desired == current.value) return@authenticated false
            val body = named(snapshot.name, info.session).apply { add(snapshot.name, desired.deepCopy()) }
            try {
                // Verify the new value on a fresh connection because SET acknowledgements vary.
                client.sendOnly(1040, body)
            } catch (error: IOException) {
                throw IOException("The settings change could not be verified. Reload settings before retrying.", error)
            }
            true
        }
        if (!changed) return
        val readback = try { loadSettings(snapshot.kind, snapshot.channel) } catch (error: IOException) {
            throw IOException("The settings change could not be verified. Reconnect and reload settings before retrying.", error)
        }
        if (readback.value != desired) {
            throw IOException("The settings change could not be verified: the recorder returned different values. Reload before retrying.")
        }
    }

    /** Successful return means sent; no reboot acknowledgement or subsequent reboot has been verified. */
    fun reboot() = authenticated { client, info ->
        client.sendOnly(1450, named("OPMachine", info.session).apply {
            add("OPMachine", JsonObject().apply { addProperty("Action", "Reboot") })
        })
    }

    /** Invoke only for the user's explicit reset action. Successful return means sent, not confirmed. */
    fun factoryReset() = authenticated { client, info ->
        client.sendOnly(1450, named("OPDefaultConfig", info.session).apply {
            add("OPDefaultConfig", JsonObject().apply {
                for (key in listOf("Account", "Alarm", "CameraPARAM", "CommPtz", "Encode", "General",
                    "NetCommon", "NetServer", "Preview", "Record")) addProperty(key, true)
            })
        })
    }

    private fun loadSettings(client: DvrClient, info: LoginInfo, kind: SettingsKind, channel: Int): SettingsSnapshot {
        if (kind.channelScoped) validateChannel(channel, info)
        val name = settingsName(kind, channel)
        val getName = if (kind == SettingsKind.VIDEO) "Simplify.Encode" else name
        val deviceInfo = kind == SettingsKind.SYSTEM_INFO || kind == SettingsKind.STORAGE_INFO
        val reply = client.request(if (deviceInfo) 1020 else 1042, named(getName, info.session), if (deviceInfo) 1021 else 1043)
        val returned = reply.get(getName) ?: throw ProtocolException("Recorder settings response has an unsupported shape for $getName.")
        val value = if (kind == SettingsKind.VIDEO) {
            if (!returned.isJsonArray || channel >= returned.asJsonArray.size()) {
                throw ProtocolException("Recorder did not return a video settings array containing this channel.")
            }
            returned.asJsonArray[channel]
        } else returned
        if (value.isJsonNull || (!value.isJsonObject && !value.isJsonArray)) {
            throw ProtocolException("Recorder returned an unsupported settings value for $getName.")
        }
        if (kind == SettingsKind.VIDEO && !value.isJsonObject) {
            throw ProtocolException("Recorder returned an unsupported video settings value.")
        }
        return SettingsSnapshot(kind, channel, name, value.deepCopy())
    }

    private inline fun <T> authenticated(block: (DvrClient, LoginInfo) -> T): T = openClient().use { client ->
        synchronized(activeClients) {
            if (cancelled) throw IOException("Recorder request cancelled")
            activeClients.add(client)
        }
        try { block(client, client.login(profile.credentials())) }
        finally { synchronized(activeClients) { activeClients.remove(client) } }
    }
}

private val RECORDER_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)

private fun named(name: String, session: Int) = JsonObject().apply {
    addProperty("Name", name)
    addProperty("SessionID", "0x${Integer.toHexString(session)}")
}

private fun validateChannel(channel: Int, info: LoginInfo) {
    require(channel in 0 until info.channelCount) { "The recorder does not expose this camera channel." }
}

private fun settingsName(kind: SettingsKind, channel: Int): String = when (kind) {
    SettingsKind.VIDEO -> "Simplify.Encode.[${channel.toString(16)}]"
    SettingsKind.NETWORK -> "NetWork.NetCommon"
    SettingsKind.WIFI -> "NetWork.Wifi"
    SettingsKind.EMAIL -> "NetWork.NetEmail"
    SettingsKind.RECORDING -> "Record.[${channel.toString(16)}]"
    SettingsKind.MOTION -> "Detect.MotionDetect.[${channel.toString(16)}]"
    SettingsKind.ALARM -> "Alarm.LocalAlarm.[${channel.toString(16)}]"
    SettingsKind.CLOCK_LOCATION -> "General.Location"
    SettingsKind.GENERAL -> "General.General"
    SettingsKind.SYSTEM_INFO -> "SystemInfo"
    SettingsKind.STORAGE_INFO -> "StorageInfo"
}

private fun parseRecordingPage(reply: JsonObject, channel: Int, picture: Boolean): List<Recording> {
    // The recording list uses fields in sorted key order. Reject unsupported layouts.
    if (reply.keySet() == setOf("Name", "Ret", "SessionID") &&
        reply.get("Name").isJsonPrimitive && reply.get("Name").asJsonPrimitive.isString &&
        reply.get("Name").asString == "OPFileQuery") return emptyList()
    if (reply.size() != 4) throw ProtocolException("Recorder returned an unsupported recording-list shape.")
    val value = reply.entrySet().sortedBy { it.key }[1].value
    if (!value.isJsonArray || value.asJsonArray.size() > 4096) {
        throw ProtocolException("Recorder returned an unsupported recording-list page.")
    }
    return value.asJsonArray.map { item ->
        if (!item.isJsonObject) throw ProtocolException("Recorder returned an invalid recording entry.")
        val fields = item.asJsonObject.entrySet().sortedBy { it.key }.map { it.value }
        if (fields.size < 5) throw ProtocolException("Recorder returned an incomplete recording entry.")
        val start = recordingDate(fields[0])
        val end = recordingDate(fields[2])
        if (end.isBefore(start)) throw ProtocolException("Recorder returned a recording with reversed timestamps.")
        val hexSize = recordingString(fields[3]).removePrefix("0x").removePrefix("0X")
        if (hexSize.isEmpty() || hexSize.any { it.digitToIntOrNull(16) == null }) {
            throw ProtocolException("Recorder returned an invalid recording length.")
        }
        val size = try { Math.multiplyExact(hexSize.toLong(16), 1024L) }
        catch (_: NumberFormatException) { throw ProtocolException("Recorder recording length is too large.") }
        catch (_: ArithmeticException) { throw ProtocolException("Recorder recording length is too large.") }
        val file = recordingString(fields[4])
        if (file.isEmpty() || '\u0000' in file) throw ProtocolException("Recorder returned an invalid recording filename.")
        Recording(file, channel, start, end, size, picture)
    }
}

private fun recordingString(value: JsonElement): String {
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) throw ProtocolException("Recorder returned an invalid recording field type.")
    return value.asString
}

private fun recordingDate(value: JsonElement): LocalDateTime {
    val text = recordingString(value)
    if (text.length != 19) throw ProtocolException("Recorder returned an unsupported recording timestamp.")
    return try { LocalDateTime.parse(text, RECORDER_TIME) }
    catch (_: DateTimeParseException) { throw ProtocolException("Recorder returned an invalid recording timestamp.") }
}

private fun mergePreservingFields(original: JsonElement, edited: JsonElement): JsonElement {
    if (original.isJsonObject && edited.isJsonObject) {
        val result = original.deepCopy().asJsonObject
        for ((name, value) in edited.asJsonObject.entrySet()) {
            require(original.asJsonObject.has(name)) { "New settings fields are not supported; reload the recorder settings." }
            result.add(name, mergePreservingFields(original.asJsonObject.get(name), value))
        }
        return result
    }
    if (original.isJsonArray && edited.isJsonArray) {
        require(original.asJsonArray.size() == edited.asJsonArray.size()) { "Keep the recorder's existing settings array size." }
        return JsonArray().apply {
            for (index in 0 until original.asJsonArray.size()) add(mergePreservingFields(original.asJsonArray[index], edited.asJsonArray[index]))
        }
    }
    if (original.isJsonNull && edited.isJsonNull) return edited.deepCopy()
    require(original.isJsonPrimitive && edited.isJsonPrimitive) { "Keep the recorder's existing settings field types." }
    val a = original.asJsonPrimitive
    val b = edited.asJsonPrimitive
    require(a.isBoolean == b.isBoolean && a.isString == b.isString && a.isNumber == b.isNumber) {
        "Keep the recorder's existing settings field types."
    }
    return edited.deepCopy()
}

private fun requireKnownChanges(kind: SettingsKind, original: JsonElement, desired: JsonElement, path: String = "") {
    if (original == desired) return
    if (original.isJsonObject && desired.isJsonObject) {
        for ((name, value) in desired.asJsonObject.entrySet()) {
            val before = original.asJsonObject.get(name)
            // Literal delimiters in an unknown key must not match a writable nested path.
            require(before == value || ('.' !in name && '/' !in name)) { "Unknown recorder fields are read-only." }
            requireKnownChanges(kind, before, value, if (path.isEmpty()) name else "$path.$name")
        }
    } else if (original.isJsonArray && desired.isJsonArray) {
        for (index in 0 until original.asJsonArray.size()) {
            requireKnownChanges(kind, original.asJsonArray[index], desired.asJsonArray[index], "$path/${index + 1}")
        }
    } else {
        require(isEditableSetting(kind, path)) { "Unknown recorder fields are read-only." }
    }
}
