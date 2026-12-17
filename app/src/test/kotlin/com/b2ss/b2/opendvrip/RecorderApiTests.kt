package com.b2ss.b2.opendvrip

import org.junit.Test
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.b2ss.b2.opendvrip.protocol.DvrClient
import com.b2ss.b2.opendvrip.protocol.DvrFraming
import com.b2ss.b2.opendvrip.protocol.DvrJson
import com.b2ss.b2.opendvrip.protocol.DvrPacket
import com.b2ss.b2.opendvrip.protocol.ProtocolException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

private fun json(text: String): JsonObject = JsonParser.parseString(text).asJsonObject
private val profile = RecorderProfile("192.0.2.10", 34567, "admin", "synthetic-password")
private val from = LocalDateTime.of(2026, 10, 23, 10, 0)
private val to = LocalDateTime.of(2026, 10, 23, 11, 0)
private val fixtureDate = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")

private fun reply(command: Int, value: JsonObject, session: Int): ByteArray {
    val body = value.toString().toByteArray()
    return ByteBuffer.allocate(20 + body.size).order(ByteOrder.LITTLE_ENDIAN)
        .put(0xff.toByte()).put(0).putShort(0).putInt(session).putInt(0).putShort(0)
        .putShort(command.toShort()).putInt(body.size).put(body).array()
}

private class Wire(vararg replies: Pair<Int, JsonObject>, val session: Int = 0x1234) {
    val output = ByteArrayOutputStream()
    var closed = false
    private val bytes = reply(1001, json("""{"Ret":100,"ChannelNum":8,"AliveInterval":20}"""), session) +
        replies.fold(byteArrayOf()) { bytes, (command, value) -> bytes + reply(command, value, session) }
    fun client() = DvrClient(object : ByteArrayInputStream(bytes) {
        override fun close() { closed = true; super.close() }
    }, output)
    fun packets(): List<DvrPacket> {
        val input = ByteArrayInputStream(output.toByteArray())
        return buildList { while (input.available() > 0) add(DvrFraming.read(input)) }
    }
    fun body(index: Int = 1) = DvrJson.decode(packets()[index].payload)
}

private fun api(vararg wires: Wire): RecorderApi {
    val queue = ArrayDeque(wires.toList())
    return RecorderApi(profile) { check(queue.isNotEmpty()) { "Unexpected connection" }; queue.removeFirst().client() }
}

private inline fun <reified T : Throwable> fails(block: () -> Unit): T {
    try { block() } catch (error: Throwable) {
        check(error is T) { "Expected ${T::class.java.simpleName}, got ${error::class.java.simpleName}: ${error.message}" }
        return error
    }
    error("Expected ${T::class.java.simpleName}")
}

private fun recordingItem(index: Int): JsonObject = json("""{
    "BeginTime":"${from.plusSeconds(index * 10L).format(fixtureDate)}",
    "DiskNo":0,
    "EndTime":"${from.plusSeconds(index * 10L + 10L).format(fixtureDate)}",
    "FileLength":"00000002",
    "FileName":"synthetic-file-$index.h264"
}""")

private fun page(vararg items: JsonObject): JsonObject = JsonObject().apply {
    addProperty("Name", "OPFileQuery")
    add("OPFileQuery", com.google.gson.JsonArray().apply { items.forEach(::add) })
    addProperty("Ret", 100)
    addProperty("SessionID", "0x1234")
}

private val originalVideo = json("""{
  "MainFormat":{"Audio":{"BitRate":64,"MaxVolume":100,"SampleRate":8000},"AudioEnable":true,
    "Video":{"BitRate":1024,"BitRateControl":"CBR","Compression":"H.264","FPS":15,"GOP":30,"Quality":5,"Resolution":"D1","VendorHint":"retain"},"VideoEnable":true},
  "ExtraFormat":{"Audio":{"BitRate":64,"MaxVolume":100,"SampleRate":8000},"AudioEnable":false,
    "Video":{"BitRate":128,"BitRateControl":"VBR","Compression":"H.264","FPS":8,"GOP":16,"Quality":3,"Resolution":"CIF"},"VideoEnable":true},
  "VendorExtension":{"Keep":[1,"unchanged"]}
}""")

private fun settingsReply(name: String, value: JsonElement): JsonObject = JsonObject().apply {
    addProperty("Name", name); addProperty("Ret", 100); addProperty("SessionID", "0x1234")
    add(name, value.deepCopy())
}

private fun videoReply(value: JsonElement = originalVideo): JsonObject = settingsReply("Simplify.Encode",
    com.google.gson.JsonArray().apply { repeat(8) { add(value.deepCopy()) } })

class RecorderApiTests {
    @Test
    fun `motion area capability uses the selected channel and never writes`() {
        val info = json("""{"GridRow":18,"GridColumn":22}""")
        val wire = Wire(1361 to settingsReply("MotionArea", info))
        check(api(wire).readMotionLayout(2) == MotionLayout(22, 18))
        check(wire.packets().map { it.command } == listOf(1000, 1360))
        check(wire.body() == json("""{"Name":"MotionArea","SessionID":"0x1234"}"""))
        val cameras = JsonParser.parseString("""[{},{"GridRow":7,"GridColumn":10}]""")
        check(motionLayout(cameras, 1) == MotionLayout(10, 7))
        check(motionLayout(cameras, 0) == null && motionLayout(cameras, 2) == null)
        check(motionLayout(json("""{"GridRow":33,"GridColumn":22}"""), 0) == null)
        check(motionLayout(json("""{"GridRow":1,"GridColumn":0}"""), 0) == null)
    }

    @Test
    fun `16 by 12 recorder pattern has a diagonal and a clear fourteenth column`() {
        val rows = listOf("DFFE", "DFFD", "DFFB", "DFF7", "DFEF", "DFDF", "DFBF", "DF7F", "DEFF", "DDFF", "DBFF", "D7FF")
        val source = com.google.gson.JsonArray().apply {
            rows.forEach { add("0xFFFF$it") }
            repeat(20) { add("0xFFFFFFFF") }
        }
        val grid = MotionLayout(16, 12)
        val region = checkNotNull(MotionRegion.parse(source))
        for (y in 0 until grid.rows) for (x in 0 until grid.columns) {
            check(region.enabled(grid, x, y) == (x != y && x != 13))
        }
        check(!region.hasChanges() && region.encode() == source)
        region.set(grid, 0, 0, true)
        check(region.hasChanges() && region.encode()[0].asString == "0xFFFFDFFF")
        region.set(grid, 0, 0, false)
        check(!region.hasChanges() && region.encode() == source)
    }

    @Test
    fun `motion grid only updates selected bits, preserves unseen data and verifies readback`() {
        val original = settingsFixture(SettingsKind.MOTION)
        val values = original.getAsJsonArray("Region")
        repeat(32) { values.set(it, com.google.gson.JsonPrimitive("0xFFC00000")) }
        val region = checkNotNull(MotionRegion.parse(values))
        val grid = MotionLayout(22, 18)
        check(!region.enabled(grid, 0, 0))
        region.set(grid, 0, 0, true)
        region.set(grid, 21, 17, true)
        check(region.enabled(grid.copy(flipX = true, flipY = true), 0, 0))
        check(!region.enabled(grid.copy(flipX = true), 0, 0))
        val desired = original.deepCopy().apply { add("Region", region.encode()) }
        check(desired.getAsJsonArray("Region")[0].asString == "0xFFC00001")
        check(desired.getAsJsonArray("Region")[17].asString == "0xFFE00000")
        check(desired.getAsJsonArray("Region")[18].asString == "0xFFC00000")
        check(values[0].asString == "0xFFC00000")
        val name = "Detect.MotionDetect.[2]"
        val write = Wire(1043 to settingsReply(name, original))
        val read = Wire(1043 to settingsReply(name, desired))
        api(write, read).saveSettings(SettingsSnapshot(SettingsKind.MOTION, 2, name, original), desired)
        check(write.body(2)[name] == desired)
        check(read.packets().map { it.command } == listOf(1000, 1042))
        region.set(grid, 0, 0, false); region.set(grid, 21, 17, false)
        check(region.encode() == values)
        region.set(MotionLayout(32, 32), 31, 31, false)
        check(region.encode()[31].asString == "0x7FC00000")
        fails<IllegalArgumentException> { region.set(grid, 22, 0, true) }
        for (invalid in listOf("", "1234", "0x100000000", "0xgggg")) {
            values.set(0, com.google.gson.JsonPrimitive(invalid))
            check(MotionRegion.parse(values) == null)
        }
        values.remove(0)
        check(MotionRegion.parse(values) == null)
    }

    @Test
    fun `cancelling a blocked search closes its active connection and releases the worker`() {
        val waiting = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.CountDownLatch(1)
        val login = ByteArrayInputStream(reply(1001, json("""{"Ret":100,"ChannelNum":8,"AliveInterval":20}"""), 0x1234))
        val input = object : java.io.InputStream() {
            override fun read(): Int {
                val value = login.read()
                if (value >= 0) return value
                waiting.countDown()
                check(released.await(3, java.util.concurrent.TimeUnit.SECONDS)) { "Cancellation did not close the connection" }
                throw IOException("Closed by cancellation")
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (login.available() > 0) return login.read(bytes, offset, length)
                return read()
            }
            override fun close() { released.countDown() }
        }
        val request = RecorderApi(profile) { DvrClient(input, ByteArrayOutputStream()) }
        val outcome = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val worker = Thread { outcome.set(runCatching { request.searchRecordings(0, from, to) }.exceptionOrNull()) }
        worker.start()
        try {
            check(waiting.await(2, java.util.concurrent.TimeUnit.SECONDS))
            request.cancel(); worker.join(2000)
            check(!worker.isAlive && outcome.get() is IOException)
        } finally { request.cancel(); worker.join(3000) }
    }

    @Test
    fun `cancelled API never authenticates a queued search`() {
        val wire = Wire()
        val cancelled = api(wire)
        cancelled.cancel()
        fails<IOException> { cancelled.searchRecordings(0, from, to) }
        check(wire.closed && wire.packets().isEmpty())
    }

    @Test
    fun `connect authenticates once and releases its one-off connection`() {
        val wire = Wire()
        check(api(wire).connect().channelCount == 8)
        check(wire.closed && wire.packets().size == 1)
    }

    @Test
    fun `recording search sends the expected query and interprets positional dates and hex KiB`() {
        val wire = Wire(1441 to page(recordingItem(0)))
        val result = api(wire).searchRecordings(3, from, to)
        check(result == listOf(Recording("synthetic-file-0.h264", 3, from, from.plusSeconds(10), 2048)))
        check(wire.packets()[1].command == 1440)
        check(wire.body() == json("""{"Name":"OPFileQuery","SessionID":"0x1234","OPFileQuery":{
            "BeginTime":"2026-10-23 10:00:00","EndTime":"2026-10-23 11:00:00","Channel":3,
            "DriverTypeMask":"0x0000FFFF","Event":"*","Type":"h264"}}"""))
        check(wire.closed)
    }

    @Test
    fun `snapshot search requests the jpg type and marks returned pictures`() {
        val item = recordingItem(0).apply { addProperty("FileName", "synthetic-picture.jpg") }
        val wire = Wire(1441 to page(item))
        val result = api(wire).searchSnapshots(3, from, to)
        check(result.single().isPicture && result.single().fileName == "synthetic-picture.jpg")
        check(wire.body()["OPFileQuery"].asJsonObject["Type"].asString == "jpg")
        check(wire.body()["OPFileQuery"].asJsonObject["Event"].asString == "*")
    }

    @Test
    fun `search pages from last end time and removes overlap without losing new files`() {
        val wire = Wire(1441 to page(*(0 until 64).map(::recordingItem).toTypedArray()),
            1441 to page(recordingItem(63), recordingItem(64)))
        val result = api(wire).searchRecordings(0, from, to)
        check(result.size == 65 && result.last().fileName == "synthetic-file-64.h264")
        check(wire.body(2)["OPFileQuery"].asJsonObject["BeginTime"].asString == "2026-10-23 10:10:40")
    }

    @Test
    fun `recording search fails explicitly on non-progressing full pages`() {
        val repeated = page(*Array(64) { recordingItem(0) })
        val wire = Wire(1441 to repeated, 1441 to repeated)
        fails<ProtocolException> { api(wire).searchRecordings(0, from, to) }
        check(wire.closed && wire.packets().size == 3)
    }

    @Test
    fun `empty search response is distinguished from malformed or oversized entries`() {
        val empty = Wire(1441 to json("""{"Name":"OPFileQuery","Ret":100,"SessionID":"0x1234"}"""))
        check(api(empty).searchRecordings(0, from, to).isEmpty())
        for ((field, value) in listOf("BeginTime" to "2026-02-30 10:00:00", "FileLength" to "0020000000000000",
            "FileName" to "")) {
            val bad = recordingItem(0).apply { addProperty(field, value) }
            fails<ProtocolException> { api(Wire(1441 to page(bad))).searchRecordings(0, from, to) }
        }
        fails<ProtocolException> { api(Wire(1441 to json("""{"Ret":100,"Noise":{},"More":0}""")))
            .searchRecordings(0, from, to) }
    }

    @Test
    fun `invalid recording range and channels do not send a query`() {
        fails<IllegalArgumentException> { api().searchRecordings(0, to, from) }
        fails<IllegalArgumentException> { api().searchRecordings(-1, from, to) }
        val wire = Wire()
        fails<IllegalArgumentException> { api(wire).searchRecordings(8, from, to) }
        check(wire.packets().size == 1 && wire.closed)
    }

    @Test
    fun `settings use exact DVRIP names and explicit system-info command`() {
        val names = mapOf(
            SettingsKind.NETWORK to "NetWork.NetCommon", SettingsKind.WIFI to "NetWork.Wifi",
            SettingsKind.EMAIL to "NetWork.NetEmail", SettingsKind.RECORDING to "Record.[2]",
            SettingsKind.MOTION to "Detect.MotionDetect.[2]", SettingsKind.ALARM to "Alarm.LocalAlarm.[2]",
            SettingsKind.CLOCK_LOCATION to "General.Location", SettingsKind.GENERAL to "General.General",
            SettingsKind.SYSTEM_INFO to "SystemInfo", SettingsKind.STORAGE_INFO to "StorageInfo")
        for ((kind, name) in names) {
            val isInfo = kind == SettingsKind.SYSTEM_INFO || kind == SettingsKind.STORAGE_INFO
            val value: JsonElement = if (kind == SettingsKind.STORAGE_INFO) com.google.gson.JsonArray()
                else json("""{"UnmappedField":{"Nested":42}}""")
            val wire = Wire((if (isInfo) 1021 else 1043) to settingsReply(name, value))
            val snapshot = api(wire).loadSettings(kind, 2)
            check(snapshot.name == name && snapshot.value == value)
            check(wire.packets()[1].command == if (isInfo) 1020 else 1042)
            check(wire.body() == json("""{"Name":"$name","SessionID":"0x1234"}"""))
            check(kind.writable == !isInfo && wire.closed)
        }
    }

    @Test
    fun `storage inventory retains disk and partition fields and cannot be written`() {
        val inventory = JsonParser.parseString("""[{"PartNumber":1,"PlysicalNo":7,"Partition":[{
            "DirverType":0,"LogicSerialNo":4,"Status":0,"IsCurrent":true,
            "NewStartTime":"2026-10-23 10:00:00","NewEndTime":"2026-10-23 11:00:00",
            "OldStartTime":"2026-10-22 10:00:00","OldEndTime":"2026-10-22 11:00:00",
            "TotalSpace":"00000010","RemainSpace":"00000002","VendorField":"retained"}]}]""")
        val wire = Wire(1021 to settingsReply("StorageInfo", inventory))
        val snapshot = api(wire).loadSettings(SettingsKind.STORAGE_INFO, 255)
        check(snapshot.name == "StorageInfo" && snapshot.value == inventory && snapshot.value !== inventory)
        check(SettingsKind.STORAGE_INFO.title == "Storage" && !SettingsKind.STORAGE_INFO.channelScoped)
        check(!SettingsKind.STORAGE_INFO.writable && !isEditableSetting(SettingsKind.STORAGE_INFO, "PlysicalNo"))
        check(wire.body() == json("""{"Name":"StorageInfo","SessionID":"0x1234"}"""))
        check(wire.packets().map { it.command } == listOf(1000, 1020) && wire.closed)
        fails<IllegalArgumentException> { api().saveSettings(snapshot, inventory) }
        val empty = Wire(1021 to settingsReply("StorageInfo", com.google.gson.JsonArray()))
        check(api(empty).loadSettings(SettingsKind.STORAGE_INFO, 0).value.asJsonArray.size() == 0)
    }

    @Test
    fun `video settings select one channel while preserving the recorder object`() {
        val wire = Wire(1043 to videoReply())
        val snapshot = api(wire).loadSettings(SettingsKind.VIDEO, 2)
        check(snapshot.name == "Simplify.Encode.[2]" && snapshot.value == originalVideo)
        check(wire.body()["Name"].asString == "Simplify.Encode")
        check(SettingsKind.VIDEO.writable && SettingsKind.VIDEO.channelScoped)
        fails<ProtocolException> { api(Wire(1043 to settingsReply("WrongName", originalVideo)))
            .loadSettings(SettingsKind.VIDEO, 2) }
    }

    @Test
    fun `frame-rate helper reads the selected stream's integer FPS`() {
        val extra = Wire(1043 to videoReply())
        val main = Wire(1043 to videoReply())
        check(api(extra).videoFps(0, false) == 8.0)
        check(api(main).videoFps(0, true) == 15.0)
        val noRate = originalVideo.deepCopy().apply { getAsJsonObject("MainFormat").getAsJsonObject("Video").remove("FPS") }
        check(api(Wire(1043 to videoReply(noRate))).videoFps(0, true) == null)
    }

    @Test
    fun `video save preserves unknown fields and confirms a fresh-session readback`() {
        val expected = originalVideo.deepCopy().apply {
            getAsJsonObject("MainFormat").getAsJsonObject("Video").addProperty("FPS", 20)
        }
        val write = Wire(1043 to videoReply())
        val read = Wire(1043 to videoReply(expected), session = 0x5678)
        api(write, read).saveSettings(SettingsSnapshot(SettingsKind.VIDEO, 2, "Simplify.Encode.[2]", originalVideo),
            json("""{"MainFormat":{"Video":{"FPS":20}}}"""))
        val packet = write.packets().last()
        check(packet.command == 1040 && write.packets().size == 3)
        check(write.body(2) == JsonObject().apply {
            addProperty("Name", "Simplify.Encode.[2]"); addProperty("SessionID", "0x1234")
            add("Simplify.Encode.[2]", expected)
        })
        check(read.body()["SessionID"].asString == "0x5678")
        check(originalVideo.getAsJsonObject("MainFormat").getAsJsonObject("Video")["FPS"].asInt == 15)
        check(write.closed && read.closed)
    }

    @Test
    fun `video save rejects concurrent changes before mutation and never invents confirmation`() {
        val snapshot = SettingsSnapshot(SettingsKind.VIDEO, 2, "Simplify.Encode.[2]", originalVideo)
        val patch = json("""{"MainFormat":{"Video":{"FPS":20}}}""")
        val concurrent = originalVideo.deepCopy().apply { addProperty("NewDeviceValue", 1) }
        val changed = Wire(1043 to videoReply(concurrent))
        fails<IOException> { api(changed).saveSettings(snapshot, patch) }
        check(changed.packets().map { it.command } == listOf(1000, 1042))
        val unconfirmed = api(Wire(1043 to videoReply()), Wire(1043 to videoReply()))
        val failure = fails<IOException> { unconfirmed.saveSettings(snapshot, patch) }
        check(failure.message!!.contains("verif", ignoreCase = true))
    }

    @Test
    fun `read-only setting writes and changed video field types never reach transport`() {
        fails<IllegalArgumentException> { api().saveSettings(
            SettingsSnapshot(SettingsKind.SYSTEM_INFO, 0, "SystemInfo", json("{}")), json("{}")) }
        fails<IllegalArgumentException> { api().saveSettings(
            SettingsSnapshot(SettingsKind.VIDEO, 0, "Simplify.Encode.[0]", originalVideo),
            json("""{"MainFormat":{"Video":{"FPS":"20"}}}""")) }
    }

    @Test
    fun `unknown fields remain read-only even when their type or dotted name looks valid`() {
        for (patch in listOf(json("""{"VendorExtension":{"Keep":[2,"unchanged"]}}"""),
            json("""{"MainFormat":{"Video":{"VendorHint":"changed"}}}"""))) {
            fails<IllegalArgumentException> { api().saveSettings(
                SettingsSnapshot(SettingsKind.VIDEO, 0, "Simplify.Encode.[0]", originalVideo), patch) }
        }
        val compound = originalVideo.deepCopy().apply { addProperty("MainFormat.Video.FPS", 15) }
        fails<IllegalArgumentException> { api().saveSettings(
            SettingsSnapshot(SettingsKind.VIDEO, 0, "Simplify.Encode.[0]", compound),
            json("""{"MainFormat.Video.FPS":20}""")) }
    }

    @Test
    fun `general settings write preserves unknown fields and verifies returned values`() {
        val original = json("""{"AutoLogOut":10,"LocalNo":1,"MachineName":"Home","OverWrite":"StopRecord",
            "SnapInterval":5,"VideoOutPut":"PAL","UnknownFlag":true}""")
        val expected = original.deepCopy().apply { addProperty("OverWrite", "OverWrite") }
        val write = Wire(1043 to settingsReply("General.General", original))
        val read = Wire(1043 to settingsReply("General.General", expected))
        api(write, read).saveSettings(SettingsSnapshot(SettingsKind.GENERAL, 0, "General.General", original),
            json("""{"OverWrite":"OverWrite"}"""))
        check(write.packets().last().command == 1040)
        check(write.body(2)["General.General"] == expected)
        fails<IllegalArgumentException> { api().saveSettings(
            SettingsSnapshot(SettingsKind.GENERAL, 0, "General.General", original),
            json("""{"AutoLogOut":0.25}""")) }
    }

    @Test
    fun `other writable settings preserve returned data and require readback`() {
        val cases = listOf(
            Triple(SettingsKind.NETWORK, "NetWork.NetCommon", json("""{"HostName":"New name"}""")),
            Triple(SettingsKind.WIFI, "NetWork.Wifi", json("""{"SSID":"New SSID"}""")),
            Triple(SettingsKind.EMAIL, "NetWork.NetEmail", json("""{"Title":"New title"}""")),
            Triple(SettingsKind.RECORDING, "Record.[2]", json("""{"PacketLength":30}""")),
            Triple(SettingsKind.MOTION, "Detect.MotionDetect.[2]", json("""{"Level":3}""")),
            Triple(SettingsKind.ALARM, "Alarm.LocalAlarm.[2]", json("""{"Enable":true}""")),
            Triple(SettingsKind.CLOCK_LOCATION, "General.Location", json("""{"Language":"English"}""")))
        for ((kind, name, patch) in cases) {
            val original = settingsFixture(kind).apply { addProperty("UnknownFirmwareField", "retained") }
            val desired = original.deepCopy().apply { for ((key, value) in patch.entrySet()) add(key, value.deepCopy()) }
            val write = Wire(1043 to settingsReply(name, original))
            val read = Wire(1043 to settingsReply(name, desired))
            api(write, read).saveSettings(SettingsSnapshot(kind, 2, name, original), patch)
            check(write.packets().last().command == 1040 && write.body(2)[name] == desired)
            check(write.closed && read.closed)
        }
    }

    @Test
    fun `system actions send requests without claiming an acknowledgement`() {
        val restart = Wire()
        api(restart).reboot()
        check(restart.packets().last().command == 1450)
        check(restart.body() == json("""{"Name":"OPMachine","SessionID":"0x1234","OPMachine":{"Action":"Reboot"}}"""))
        val reset = Wire()
        api(reset).factoryReset()
        check(reset.body() == json("""{"Name":"OPDefaultConfig","SessionID":"0x1234","OPDefaultConfig":{
            "Account":true,"Alarm":true,"CameraPARAM":true,"CommPtz":true,"Encode":true,"General":true,
            "NetCommon":true,"NetServer":true,"Preview":true,"Record":true}}"""))
        check(restart.closed && reset.closed)
    }

    @Test
    fun `clock reads use the flat reply and reject invalid recorder dates`() {
        val wire = Wire(1453 to json("""{"Name":"OPTimeQuery","Ret":100,"SessionID":"0x1234","OPTimeQuery":"2026-10-03 01:02:03"}"""))
        check(api(wire).readClock() == LocalDateTime.of(2026, 10, 3, 1, 2, 3))
        check(wire.packets().last().command == 1452)
        check(wire.body() == json("""{"Name":"OPTimeQuery","SessionID":"0x1234"}"""))
        fails<ProtocolException> { api(Wire(1453 to json("""{"Ret":100,"OPTimeQuery":"2026-02-30 01:02:03"}"""))).readClock() }
    }

    @Test
    fun `clock write uses unpadded legacy date and requires plausible fresh-session readback`() {
        val requested = LocalDateTime.of(2026, 10, 3, 1, 2, 3)
        val write = Wire()
        val read = Wire(1453 to json("""{"Ret":100,"OPTimeQuery":"2026-10-03 01:02:04"}"""), session = 0x5678)
        api(write, read).setClock(requested)
        check(write.packets().last().command == 1450)
        check(write.body() == json("""{"Name":"OPTimeSetting","SessionID":"0x1234","OPTimeSetting":"2026-10-3 1:2:3"}"""))
        check(write.closed && read.closed)
        val failure = fails<IOException> { api(Wire(), Wire(1453 to json("""{"Ret":100,"OPTimeQuery":"2026-10-03 01:07:03"}""")))
            .setClock(requested) }
        check(failure.message!!.contains("verif", ignoreCase = true))
    }

    @Test
    fun `PTZ taps send the start and stop on one authenticated connection`() {
        for ((command, expected) in listOf(PtzCommand.UP to "DirectionUp", PtzCommand.ZOOM_IN to "ZoomTile",
            PtzCommand.ZOOM_OUT to "ZoomWide", PtzCommand.IRIS_OPEN to "IRISLarge")) {
            val wire = Wire()
            api(wire).ptzPulse(2, command, 4)
            check(wire.packets().map { it.command } == listOf(1000, 1400, 1400))
            for ((index, preset) in listOf(1 to 65535, 2 to -1)) {
                check(wire.body(index) == json("""{"Name":"OPPTZControl","SessionID":"0x1234",
                    "OPPTZControl":{"Command":"$expected","Parameter":{"AUX":{"Number":0,"Status":"On"},
                    "Channel":2,"MenuOpts":"Enter","Pattern":"Start","Preset":$preset,"Step":4,"Tour":0}}}"""))
            }
            check(wire.closed)
        }
    }
}
